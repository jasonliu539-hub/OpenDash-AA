package app.pillion.android.aa

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import app.pillion.core.Logger
import com.andrerinas.openheadunit.aap.protocol.proto.Common
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import com.google.protobuf.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Android Auto Projection (AAP) loopback client connecting directly to `127.0.0.1:5277`
 * (the built-in Android Auto Head Unit Server) and decoding H.264 directly onto [outputSurface]
 * via hardware `MediaCodec("video/avc")` with a dedicated output drain thread.
 *
 * Crucial design invariant:
 * - **SOLE DIALER OF PORT 5277**: Android Auto's Head Unit Server hands every `accept()`ed socket
 *   to its car service with no timeout; an empty TCP probe socket wedges port 5277 deaf! Therefore
 *   ONLY [LocalAaClient] ever connects to `127.0.0.1:5277`, immediately speaking AAP on every socket,
 *   sending `ByeByeRequest` on stop, and triggering [onServerNotListening] (`ConnectException`) or
 *   [onServerWedged] (`VersionResponse` silence timeout) for automated Accessibility recovery.
 */
internal class LocalAaClient(
    private val context: Context,
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    initialAaWidth: Int = 1280,
    initialAaHeight: Int = 720,
    initialAaDpi: Int = 256,
    initialMarginWidth: Int = 0,
    initialMarginHeight: Int = 16,
    private val onActiveMarginsChanged: ((srcW: Int, srcH: Int, marginW: Int, marginH: Int) -> Unit)? = null,
    private val onServerNotListening: (() -> Unit)? = null,
    private val onServerWedged: (() -> Unit)? = null,
    private val onServerClosed: (() -> Unit)? = null,
    private val onRoadNameChanged: ((String) -> Unit)? = null,
) {
    enum class State {
        IDLE,
        WAITING_FOR_SERVER,
        SERVER_WEDGED,
        HANDSHAKING,
        PROJECTING,
        STOPPED,
    }

    @Volatile var aaWidth: Int = initialAaWidth
        private set
    @Volatile var aaHeight: Int = initialAaHeight
        private set
    @Volatile var aaDpi: Int = initialAaDpi
        private set
    @Volatile var marginWidth: Int = evenMargin(initialMarginWidth)
        private set
    @Volatile var marginHeight: Int = evenMargin(initialMarginHeight)
        private set

    /** True once port 5277 was observed listening (even if wedged) during this session, so Stop knows whether to auto-stop. */
    @Volatile var sawServerListeningInSession: Boolean = false
        private set

    @Volatile private var hadActiveProjectionInSession: Boolean = false
    @Volatile private var reconnectingForConfigChange: Boolean = false
    @Volatile private var serverSentExplicitShutdown: Boolean = false
    @Volatile private var suppressShutdownUntilMs: Long = 0L

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _statusText = MutableStateFlow("AA: Idle")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    val decodedFrames = AtomicLong(0L)
    private val loggedFirstTouch = AtomicLong(0L)

    private data class OutboundProto(
        val channel: Int,
        val type: Int,
        val proto: Message,
    )

    @Volatile private var running = false
    private var workerJob: Job? = null
    private val ioDispatchScope = CoroutineScope(Dispatchers.IO)
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeSsl: AaSslSession? = null
    @Volatile private var activeOutput: OutputStream? = null
    @Volatile private var activeOutboundQueue: Channel<OutboundProto>? = null
    @Volatile private var modernGal6: Boolean = false
    @Volatile private var useCompatibilityOnNextOpen: Boolean = false

    @Volatile private var videoSessionId: Int = 0
    @Volatile private var videoAckless: Boolean = false
    @Volatile private var audio2SessionId: Int = 0
    @Volatile private var audio2Ackless: Boolean = false
    @Volatile private var lastReportedRoadName: String = ""
    @Volatile private var hasCurrentRoadFromPosition: Boolean = false

    @Volatile private var activeCodecWidth: Int = initialAaWidth
    @Volatile private var activeCodecHeight: Int = initialAaHeight
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null

    private var decoder: MediaCodec? = null
    @Volatile private var decoderRunning = false
    private var decoderOutputThread: Thread? = null
    private val decoderLock = Any()

    private fun isShutdownSuppressed(): Boolean =
        reconnectingForConfigChange ||
            SystemClock.elapsedRealtime() < suppressShutdownUntilMs ||
            AaServerAccessibilityService.isAutomationInFlight

    fun start(scope: CoroutineScope, outputSurface: Surface) {
        if (workerJob != null) return
        running = true
        hadActiveProjectionInSession = false
        reconnectingForConfigChange = false
        serverSentExplicitShutdown = false
        suppressShutdownUntilMs = 0L
        _state.value = State.WAITING_FOR_SERVER
        _statusText.value = "AA: Connecting to 127.0.0.1:$port…"
        workerJob = scope.launch(Dispatchers.IO) {
            var notifyServerClosedAfterExit = false
            while (running && isActive) {
                try {
                    runSingleSession(outputSurface)
                    if (running && serverSentExplicitShutdown && !isShutdownSuppressed()) {
                        Logger.d("aa-client: Head Unit Server closed projection cleanly; ending session")
                        running = false
                        notifyServerClosedAfterExit = true
                        break
                    }
                } catch (e: ConnectException) {
                    if (running) {
                        if (hadActiveProjectionInSession && !isShutdownSuppressed()) {
                            Logger.d("aa-client: Head Unit Server (127.0.0.1:$port) stopped after active session; returning home")
                            running = false
                            notifyServerClosedAfterExit = true
                            break
                        }
                        _state.value = State.WAITING_FOR_SERVER
                        _statusText.value = "AA: Waiting for Head Unit Server (127.0.0.1:$port)…"
                        onServerNotListening?.invoke()
                    }
                } catch (t: Throwable) {
                    if (running) {
                        if (serverSentExplicitShutdown && !isShutdownSuppressed()) {
                            Logger.d("aa-client: Head Unit Server closed session; stopping")
                            running = false
                            notifyServerClosedAfterExit = true
                            break
                        }
                        Logger.d("aa-client: session ended (${t.javaClass.simpleName}: ${t.message}); retrying")
                        Log.w(TAG, "AA session ended (${t.javaClass.simpleName}: ${t.message}); retrying in 1200ms")
                    }
                } finally {
                    closeActiveTransport(sendByeBye = false)
                    releaseDecoder()
                }
                if (running && isActive) {
                    val waitMs = if (reconnectingForConfigChange || SystemClock.elapsedRealtime() < suppressShutdownUntilMs) 300L else 1200L
                    reconnectingForConfigChange = false
                    delay(waitMs)
                }
            }
            _state.value = State.STOPPED
            _statusText.value = "AA: Stopped"
            if (notifyServerClosedAfterExit) {
                sawServerListeningInSession = false // server is already closed; skip redundant auto-stop
                runCatching { onServerClosed?.invoke() }
            }
        }
    }

    fun stop() {
        running = false
        val ssl = activeSsl
        val out = activeOutput
        val sock = activeSocket
        activeOutboundQueue?.close()
        activeOutboundQueue = null
        activeSsl = null
        activeOutput = null
        activeSocket = null
        if (ssl != null && out != null) {
            ioDispatchScope.launch {
                runCatching {
                    val bye = Control.ByeByeRequest.newBuilder()
                        .setReason(Control.ByeByeReason.USER_SELECTION)
                        .build()
                    sendProto(ssl, out, CHAN_CTR, Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE, bye)
                }
                runCatching { sock?.close() }
            }
        } else {
            runCatching { sock?.close() }
        }
        workerJob?.cancel()
        workerJob = null
        releaseDecoder()
        _state.value = State.STOPPED
        _statusText.value = "AA: Stopped"
    }

    /**
     * Update desired AA margins (from `DisplaySafeArea` or bike viewport switch).
     * Never writes on the UI Main Thread — enqueues onto the dedicated IO writer queue!
     */
    fun updateGeometry(newMarginWidth: Int, newMarginHeight: Int, newDpi: Int = aaDpi) {
        val mw = evenMargin(newMarginWidth)
        val mh = evenMargin(newMarginHeight)
        val dpiChanged = newDpi != aaDpi
        val marginsChanged = mw != marginWidth || mh != marginHeight
        marginWidth = mw
        marginHeight = mh
        aaDpi = newDpi
        onActiveMarginsChanged?.invoke(activeCodecWidth, activeCodecHeight, mw, mh)

        if (dpiChanged) {
            reconnectingForConfigChange = true
            ioDispatchScope.launch {
                closeActiveTransport(sendByeBye = true)
            }
            return
        }
        if (marginsChanged && modernGal6) {
            val req = Media.UpdateUiConfigRequest.newBuilder()
                .setUiConfig(buildUiConfig(mw, mh))
                .build()
            if (enqueueProto(CHAN_VID, Media.MsgType.MEDIA_MESSAGE_UPDATE_UI_CONFIG_REQUEST_VALUE, req)) {
                Logger.d("aa-client: live UpdateUiConfigRequest queued margins=${mw}x${mh}")
            }
        }
    }

    /** Forward normalized `[0f..1f]` single-finger touch inside the unobstructed active AA region. */
    fun sendNormalizedTouch(actionMasked: Int, normX: Float, normY: Float) {
        sendSafeAreaTouch(
            actionMasked = actionMasked,
            actionIndex = 0,
            pointers = listOf(Triple(0, normX, normY)),
        )
    }

    /**
     * Forward single- or multi-touch (tap, drag, scroll, 2-finger pinch-to-zoom) normalized `[0f..1f]`
     * within the active (un-margined) Android Auto canvas.
     *
     * Safe to call directly from the Compose UI Main Thread: packets are queued lock-free onto
     * [activeOutboundQueue] and encrypted/written on `Dispatchers.IO` (avoiding `NetworkOnMainThreadException`).
     */
    fun sendSafeAreaTouch(
        actionMasked: Int,
        actionIndex: Int,
        pointers: List<Triple<Int, Float, Float>>,
    ) {
        if (pointers.isEmpty()) return
        val pointerAction = when (actionMasked) {
            MotionEvent.ACTION_DOWN -> Input.TouchEvent.PointerAction.TOUCH_ACTION_DOWN
            MotionEvent.ACTION_POINTER_DOWN -> Input.TouchEvent.PointerAction.TOUCH_ACTION_POINTER_DOWN
            MotionEvent.ACTION_MOVE -> Input.TouchEvent.PointerAction.TOUCH_ACTION_MOVE
            MotionEvent.ACTION_POINTER_UP -> Input.TouchEvent.PointerAction.TOUCH_ACTION_POINTER_UP
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> Input.TouchEvent.PointerAction.TOUCH_ACTION_UP
            else -> return
        }
        val curW = activeCodecWidth
        val curH = activeCodecHeight
        val curMw = scaledMargin(marginWidth, curW, aaWidth)
        val curMh = scaledMargin(marginHeight, curH, aaHeight)
        val activeW = (curW - curMw).coerceAtLeast(64)
        val activeH = (curH - curMh).coerceAtLeast(64)
        val mapped = pointers.map { (id, nx, ny) ->
            val aaX = (curMw / 2 + nx.coerceIn(0f, 1f) * activeW).roundToInt().coerceIn(0, curW - 1)
            val aaY = (curMh / 2 + ny.coerceIn(0f, 1f) * activeH).roundToInt().coerceIn(0, curH - 1)
            Triple(id, aaX, aaY)
        }
        if (pointerAction == Input.TouchEvent.PointerAction.TOUCH_ACTION_DOWN &&
            loggedFirstTouch.compareAndSet(0L, 1L)
        ) {
            val first = mapped.first()
            Logger.d("aa-client: first UI touch DOWN queued -> AA (${first.second},${first.third}) in ${curW}x${curH} margins=${curMw}x${curMh}")
        }
        enqueueMultiTouch(pointerAction, actionIndex.coerceIn(0, mapped.lastIndex), mapped)
    }

    /** Send an Android Auto hardware key press + release (e.g. `KeyEvent.KEYCODE_BACK`, `KeyEvent.KEYCODE_HOME`). */
    fun sendKeyClick(keycode: Int) {
        ioDispatchScope.launch {
            enqueueKeyState(keycode, isDown = true)
            delay(36L)
            enqueueKeyState(keycode, isDown = false)
        }
    }

    /**
     * Send an Android Auto rotary encoder step (`KEYCODE_ROTARY_CONTROLLER = 65536`) to move the
     * AA focus ring across apps, dock icons, and buttons (`delta < 0` = previous/up, `delta > 0` = next/down).
     */
    fun sendRotaryDelta(delta: Int) {
        if (delta == 0) return
        val report = Input.InputReport.newBuilder()
            .setTimestamp(SystemClock.elapsedRealtime() * 1_000_000L)
            .setRelativeEvent(
                Input.RelativeEvent.newBuilder().addData(
                    Input.RelativeEvent_Rel.newBuilder()
                        .setKeycode(KEYCODE_ROTARY_CONTROLLER)
                        .setDelta(delta),
                ),
            )
            .build()
        enqueueProto(CHAN_INP, Input.MsgType.EVENT_VALUE, report)
    }

    private fun enqueueKeyState(keycode: Int, isDown: Boolean) {
        val report = Input.InputReport.newBuilder()
            .setTimestamp(SystemClock.elapsedRealtime() * 1_000_000L)
            .setKeyEvent(
                Input.KeyEvent.newBuilder().addKeys(
                    Input.Key.newBuilder()
                        .setKeycode(keycode)
                        .setDown(isDown)
                        .setLongpress(false)
                        .setMetastate(0),
                ),
            )
            .build()
        enqueueProto(CHAN_INP, Input.MsgType.EVENT_VALUE, report)
    }

    private fun enqueueMultiTouch(
        action: Input.TouchEvent.PointerAction,
        actionIndex: Int,
        pointers: List<Triple<Int, Int, Int>>,
    ) {
        val touchBuilder = Input.TouchEvent.newBuilder()
            .setAction(action)
            .setActionIndex(actionIndex)
        for ((id, px, py) in pointers) {
            touchBuilder.addPointerData(
                Input.TouchEvent.Pointer.newBuilder()
                    .setPointerId(id)
                    .setX(px)
                    .setY(py)
                    .build(),
            )
        }
        val report = Input.InputReport.newBuilder()
            .setTimestamp(SystemClock.elapsedRealtime() * 1_000_000L)
            .setTouchEvent(touchBuilder.build())
            .build()
        enqueueProto(CHAN_INP, Input.MsgType.EVENT_VALUE, report)
    }

    private fun enqueueProto(channel: Int, type: Int, proto: Message): Boolean {
        val q = activeOutboundQueue ?: return false
        return q.trySend(OutboundProto(channel, type, proto)).isSuccess
    }

    private suspend fun runSingleSession(outputSurface: Surface) = coroutineScope {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.receiveBufferSize = 256 * 1024
        socket.sendBufferSize = 256 * 1024
        socket.connect(InetSocketAddress(host, port), 2000)
        // Port 5277 accepted TCP!
        sawServerListeningInSession = true
        activeSocket = socket

        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        activeOutput = output
        _state.value = State.HANDSHAKING
        _statusText.value = "AA: Handshaking with 127.0.0.1:$port…"

        // 1. AAP Version Negotiation (3.5s deadline so a wedged Head Unit Server is detected & healed immediately!)
        socket.soTimeout = VERSION_READ_TIMEOUT_MS
        val ssl = AaSslSession(context)
        val openMajor = if (useCompatibilityOnNextOpen) 1 else 6
        val openMinor = if (useCompatibilityOnNextOpen) 2 else 1
        useCompatibilityOnNextOpen = false

        ssl.sendRawCleartext(output, buildVersionRequest(openMajor, openMinor))
        val verReply = try {
            readVersionResponse(input)
        } catch (ste: SocketTimeoutException) {
            _state.value = State.SERVER_WEDGED
            _statusText.value = "AA: Server on 5277 is unresponsive (wedged) — restarting…"
            Logger.e("aa-client: port 5277 accepted TCP but sent 0 bytes in ${VERSION_READ_TIMEOUT_MS}ms (wedged server)", ste)
            onServerWedged?.invoke()
            throw ste
        }

        if (!verReply.accepted) {
            useCompatibilityOnNextOpen = true
            throw IOException("AA refused GAL $openMajor.$openMinor (peer=${verReply.major}.${verReply.minor} status=${verReply.status}); will retry GAL 1.2")
        }

        // Match open-headunit GalVersionPolicy: select highest implemented profile <= reply (6.1, 1.6, or 1.2)
        val (selMajor, selMinor) = when {
            openMajor >= 6 && (verReply.major > 6 || (verReply.major == 6 && verReply.minor >= 1)) -> 6 to 1
            verReply.major > 1 || (verReply.major == 1 && verReply.minor >= 6) -> 1 to 6
            else -> 1 to 2
        }
        if (selMajor != openMajor || selMinor != openMinor) {
            ssl.sendRawCleartext(output, buildVersionRequest(selMajor, selMinor))
            val confirmReply = readVersionResponse(input)
            if (!confirmReply.accepted) {
                throw IOException("AA rejected GAL step-down $selMajor.$selMinor (status=${confirmReply.status})")
            }
        }
        modernGal6 = (selMajor >= 6)
        Logger.d("aa-client: GAL negotiated active=$selMajor.$selMinor peer=${verReply.major}.${verReply.minor} modernGal6=$modernGal6")

        // 2. Channel 0 mTLS Handshake
        socket.soTimeout = 15_000
        _statusText.value = "AA: TLS handshake (GAL $selMajor.$selMinor)…"
        if (!ssl.performHandshake(input, output)) {
            throw IOException("AAP SSL handshake failed")
        }

        // 3. Plaintext AuthComplete: [0, 3, 0, 4, 0, 4, 8, 0]
        val authComplete = AaSslSession.buildCleartextAapFrame(
            channel = CHAN_CTR,
            flags = 0x03,
            type = Control.ControlMsgType.MESSAGE_AUTH_COMPLETE_VALUE,
            payload = byteArrayOf(0x08, 0x00),
        )
        ssl.sendRawCleartext(output, authComplete)
        activeSsl = ssl
        val sessionOutbound = Channel<OutboundProto>(Channel.UNLIMITED)
        activeOutboundQueue = sessionOutbound
        loggedFirstTouch.set(0L)
        socket.soTimeout = 20_000

        activeCodecWidth = aaWidth
        activeCodecHeight = aaHeight
        cachedSps = null
        cachedPps = null
        decodedFrames.set(0L)
        onActiveMarginsChanged?.invoke(activeCodecWidth, activeCodecHeight, marginWidth, marginHeight)
        _statusText.value = "AA: TLS OK · Waiting for video channel…"

        // 4a. Dedicated off-main-thread outbound writer coroutine (eliminates NetworkOnMainThreadException & TLS MAC desync)
        val writerJob = launch(Dispatchers.IO) {
            for (pkt in sessionOutbound) {
                if (!running || !isActive) break
                try {
                    sendProto(ssl, output, pkt.channel, pkt.type, pkt.proto)
                } catch (t: Throwable) {
                    Logger.e("aa-client: outbound writer failed (${t.javaClass.simpleName}: ${t.message})", t)
                    runCatching { socket.close() }
                    break
                }
            }
        }

        // 4b. Periodic 5s PingRequest keepalive (Head Unit Server answers pings but does not initiate them!)
        val keepaliveJob = launch(Dispatchers.IO) {
            while (running && isActive) {
                delay(KEEPALIVE_INTERVAL_MS)
                val ping = Control.PingRequest.newBuilder()
                    .setTimestamp(SystemClock.elapsedRealtime() * 1_000_000L)
                    .build()
                if (!enqueueProto(CHAN_CTR, Control.ControlMsgType.MESSAGE_PING_REQUEST_VALUE, ping)) {
                    break
                }
            }
        }

        try {
            // 5. Encrypted AAP Read & Dispatch Loop
            val headerBuf = ByteArray(4)
            val totalLenBuf = ByteArray(4)
            var cipherBuf = ByteArray(256 * 1024)
            val channelRuns = arrayOfNulls<FragmentRun>(256)

            while (running && isActive) {
                AaSslSession.readFully(input, headerBuf, 0, 4)
                if (headerBuf[0] == 0xFF.toByte() && headerBuf[1] == 0xFF.toByte() &&
                    headerBuf[2] == 0xFF.toByte() && headerBuf[3] == 0xFF.toByte()
                ) {
                    Logger.d("aa-client: AA server sent clean disconnect marker")
                    if (!isShutdownSuppressed()) {
                        serverSentExplicitShutdown = true
                    }
                    break
                }
                val chan = headerBuf[0].toInt() and 0xFF
                val flags = headerBuf[1].toInt() and 0xFF
                val encLen = ((headerBuf[2].toInt() and 0xFF) shl 8) or (headerBuf[3].toInt() and 0xFF)

                val isFirst = (flags and FLAG_FIRST) != 0
                val isLast = (flags and FLAG_LAST) != 0
                val isControlFlag = (flags and FLAG_CONTROL) != 0
                var declaredTotal = 0
                if (isFirst && !isLast) {
                    AaSslSession.readFully(input, totalLenBuf, 0, 4)
                    declaredTotal = ((totalLenBuf[0].toInt() and 0xFF) shl 24) or
                        ((totalLenBuf[1].toInt() and 0xFF) shl 16) or
                        ((totalLenBuf[2].toInt() and 0xFF) shl 8) or
                        (totalLenBuf[3].toInt() and 0xFF)
                }
                if (encLen > cipherBuf.size) {
                    cipherBuf = ByteArray((encLen + 4096).coerceAtMost(4 * 1024 * 1024))
                }
                AaSslSession.readFully(input, cipherBuf, 0, encLen)

                val plain = ssl.decrypt(cipherBuf, 0, encLen, output)
                if (isFirst && plain.isEmpty()) continue // TLS 1.3 KeyUpdate control-only record

                // Reassemble multi-fragment AAP messages cleanly across all channels (immune to short FIRST prefixes)
                val fullMsg: ByteArray = if (isFirst && isLast) {
                    channelRuns[chan] = null
                    plain
                } else if (isFirst) {
                    val run = FragmentRun(declaredTotal, isControlFlag)
                    if (plain.isNotEmpty()) run.buffer.write(plain)
                    channelRuns[chan] = run
                    continue
                } else {
                    val run = channelRuns[chan] ?: continue
                    if (plain.isNotEmpty()) run.buffer.write(plain)
                    if (!isLast) continue
                    channelRuns[chan] = null
                    run.buffer.toByteArray()
                }

                if (fullMsg.size < 2) continue
                val type = ((fullMsg[0].toInt() and 0xFF) shl 8) or (fullMsg[1].toInt() and 0xFF)

                // Video H.264 stream on CHAN_VID: DATA (type=0 -> 8B timestamp + Annex-B) or CODEC_CONFIG (type=1 -> Annex-B)
                if (chan == CHAN_VID && !isControlFlag &&
                    (type == Media.MsgType.MEDIA_MESSAGE_DATA_VALUE ||
                        type == Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE)
                ) {
                    val isConfig = type == Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE
                    val payloadOffset = if (isConfig) 2 else 10
                    if (fullMsg.size > payloadOffset) {
                        val nalLen = fullMsg.size - payloadOffset
                        extractParameterSets(fullMsg, payloadOffset, nalLen)
                        ensureDecoderStarted(outputSurface)
                        feedDecoder(
                            data = fullMsg,
                            offset = payloadOffset,
                            length = nalLen,
                            isCodecConfig = isConfig,
                        )
                    }
                    if (!isConfig && !videoAckless) {
                        sendVideoAck(ssl, output)
                    }
                    continue
                }

                handleControlOrServiceMessage(
                    ssl = ssl,
                    output = output,
                    outputSurface = outputSurface,
                    channel = chan,
                    isControlFlag = isControlFlag,
                    type = type,
                    body = fullMsg,
                    bodyOffset = 2,
                    bodyLen = fullMsg.size - 2,
                )
            }
        } finally {
            sessionOutbound.close()
            if (activeOutboundQueue === sessionOutbound) activeOutboundQueue = null
            keepaliveJob.cancel()
            writerJob.cancel()
        }
    }

    private fun handleControlOrServiceMessage(
        ssl: AaSslSession,
        output: OutputStream,
        outputSurface: Surface,
        channel: Int,
        isControlFlag: Boolean,
        type: Int,
        body: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
    ) {
        // 1. Channel Open Request (type == 7)
        if (type == Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE) {
            val resp = Control.ChannelOpenResponse.newBuilder()
                .setStatus(Common.MessageStatus.STATUS_SUCCESS)
                .build()
            sendProto(ssl, output, channel, Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_RESPONSE_VALUE, resp)
            Logger.d("aa-client: opened channel $channel")
            return
        }

        // 2. Control channel (0) or explicit CONTROL flag (0x04)
        if (channel == CHAN_CTR || isControlFlag) {
            when (type) {
                Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_REQUEST_VALUE -> {
                    val discovery = buildServiceDiscoveryResponse()
                    sendProto(ssl, output, CHAN_CTR, Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_RESPONSE_VALUE, discovery)
                    Logger.d("aa-client: sent ServiceDiscoveryResponse (${aaWidth}x${aaHeight}@${aaDpi}dpi, margins=${marginWidth}x${marginHeight})")
                }
                Control.ControlMsgType.MESSAGE_PING_REQUEST_VALUE -> {
                    val ping = Control.PingRequest.newBuilder().mergeFrom(body, bodyOffset, bodyLen).build()
                    val pong = Control.PingResponse.newBuilder().setTimestamp(ping.timestamp).build()
                    sendProto(ssl, output, channel, Control.ControlMsgType.MESSAGE_PING_RESPONSE_VALUE, pong)
                }
                Control.ControlMsgType.MESSAGE_PING_RESPONSE_VALUE -> Unit
                Control.ControlMsgType.MESSAGE_NAV_FOCUS_REQUEST_VALUE -> {
                    val resp = Control.NavFocusNotification.newBuilder()
                        .setFocusType(Control.NavFocusType.NAV_FOCUS_PROJECTED)
                        .build()
                    sendProto(ssl, output, channel, Control.ControlMsgType.MESSAGE_NAV_FOCUS_NOTIFICATION_VALUE, resp)
                }
                Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_REQUEST_VALUE -> {
                    val req = Control.AudioFocusRequestNotification.newBuilder()
                        .mergeFrom(body, bodyOffset, bodyLen)
                        .build()
                    val state = when (req.request) {
                        Control.AudioFocusRequestNotification.AudioFocusRequestType.RELEASE ->
                            Control.AudioFocusNotification.AudioFocusStateType.STATE_LOSS
                        Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT ->
                            Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT
                        Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT_MAY_DUCK ->
                            Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY
                        else -> Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN
                    }
                    val resp = Control.AudioFocusNotification.newBuilder().setFocusState(state).build()
                    sendProto(ssl, output, channel, Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_NOTIFICATION_VALUE, resp)
                }
                Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE -> {
                    val byeReq = runCatching {
                        Control.ByeByeRequest.newBuilder().mergeFrom(body, bodyOffset, bodyLen).build()
                    }.getOrNull()
                    val isUserExitIcon = byeReq?.reason == Control.ByeByeReason.USER_SELECTION
                    if (isUserExitIcon) {
                        // Clicking the built-in "OpenDash-AA" exit icon in AA's App Drawer cannot exit
                        // Yamaha's TFT map screen; treat it as a harmless no-op by auto-reconnecting.
                        Logger.d("aa-client: ignoring in-AA Exit icon (ByeBye USER_SELECTION); auto-reconnecting seamlessly")
                        reconnectingForConfigChange = true
                        suppressShutdownUntilMs = SystemClock.elapsedRealtime() + EXIT_ICON_RECOVERY_WINDOW_MS
                    } else if (!isShutdownSuppressed()) {
                        serverSentExplicitShutdown = true
                    }
                    val resp = Control.ByeByeResponse.newBuilder().build()
                    runCatching {
                        sendProto(ssl, output, channel, Control.ControlMsgType.MESSAGE_BYEBYE_RESPONSE_VALUE, resp)
                    }
                    closeActiveTransport(sendByeBye = false)
                }
            }
            return
        }

        // 3. Service-specific channels
        when (channel) {
            CHAN_SEN -> {
                if (type == Sensors.SensorsMsgType.SENSOR_STARTREQUEST_VALUE) {
                    val req = Sensors.SensorRequest.newBuilder().mergeFrom(body, bodyOffset, bodyLen).build()
                    val valid = req.type == Sensors.SensorType.DRIVING_STATUS || req.type == Sensors.SensorType.NIGHT
                    val resp = Sensors.SensorResponse.newBuilder()
                        .setStatus(if (valid) Common.MessageStatus.STATUS_SUCCESS else Common.MessageStatus.STATUS_INVALID_SENSOR)
                        .build()
                    sendProto(ssl, output, CHAN_SEN, Sensors.SensorsMsgType.SENSOR_STARTRESPONSE_VALUE, resp)
                    if (req.type == Sensors.SensorType.DRIVING_STATUS) {
                        val batch = Sensors.SensorBatch.newBuilder()
                            .addDrivingStatus(
                                Sensors.SensorBatch.DrivingStatusData.newBuilder()
                                    .setStatus(Sensors.SensorBatch.DrivingStatusData.Status.UNRESTRICTED_VALUE),
                            )
                            .build()
                        sendProto(ssl, output, CHAN_SEN, Sensors.SensorsMsgType.SENSOR_EVENT_VALUE, batch)
                    } else if (req.type == Sensors.SensorType.NIGHT) {
                        val batch = Sensors.SensorBatch.newBuilder()
                            .addNightMode(Sensors.SensorBatch.NightData.newBuilder().setIsNightMode(true))
                            .build()
                        sendProto(ssl, output, CHAN_SEN, Sensors.SensorsMsgType.SENSOR_EVENT_VALUE, batch)
                    }
                }
            }
            CHAN_INP -> {
                if (type == Input.MsgType.BINDINGREQUEST_VALUE) {
                    val resp = Input.BindingResponse.newBuilder()
                        .setStatus(Common.MessageStatus.STATUS_SUCCESS)
                        .build()
                    sendProto(ssl, output, CHAN_INP, Input.MsgType.BINDINGRESPONSE_VALUE, resp)
                }
            }
            CHAN_VID -> {
                when (type) {
                    Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                        val cfg = Media.Config.newBuilder()
                            .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                            .setMaxUnacked(VIDEO_MAX_UNACKED)
                            .addConfigurationIndices(0)
                            .addConfigurationIndices(1)
                            .build()
                        sendProto(ssl, output, CHAN_VID, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfg)

                        val focus = Media.VideoFocusNotification.newBuilder()
                            .setMode(Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED)
                            .setUnsolicited(true)
                            .build()
                        sendProto(ssl, output, CHAN_VID, Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE, focus)
                        Logger.d("aa-client: CHAN_VID setup READY + VIDEO_FOCUS_PROJECTED sent")
                    }
                    Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                        val start = Media.Start.newBuilder().mergeFrom(body, bodyOffset, bodyLen).build()
                        videoSessionId = start.sessionId
                        videoAckless = start.hasFlowControl() && start.flowControl == Media.Start.FlowControl.ACKLESS
                        val (selW, selH) = if (start.configurationIndex == 1) 800 to 480 else aaWidth to aaHeight
                        if (selW != activeCodecWidth || selH != activeCodecHeight) {
                            activeCodecWidth = selW
                            activeCodecHeight = selH
                            releaseDecoder()
                            val curMw = scaledMargin(marginWidth, selW, aaWidth)
                            val curMh = scaledMargin(marginHeight, selH, aaHeight)
                            onActiveMarginsChanged?.invoke(selW, selH, curMw, curMh)
                        }
                        ensureDecoderStarted(outputSurface)
                        hadActiveProjectionInSession = true
                        serverSentExplicitShutdown = false
                        _state.value = State.PROJECTING
                        _statusText.value = "AA: Live (${activeCodecWidth}×${activeCodecHeight} @ ${aaDpi} DPI)"
                        Logger.d("aa-client: CHAN_VID MediaStart sessionId=$videoSessionId cfgIdx=${start.configurationIndex} ackless=$videoAckless")
                    }
                    Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> {
                        Logger.d("aa-client: CHAN_VID MediaStop — reclaiming VIDEO_FOCUS_PROJECTED")
                        if (running && !reconnectingForConfigChange) {
                            ioDispatchScope.launch {
                                delay(180L)
                                if (running && !reconnectingForConfigChange) {
                                    val reclaim = Media.VideoFocusNotification.newBuilder()
                                        .setMode(Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED)
                                        .setUnsolicited(true)
                                        .build()
                                    enqueueProto(
                                        CHAN_VID,
                                        Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE,
                                        reclaim,
                                    )
                                }
                            }
                        }
                    }
                    Media.MsgType.MEDIA_MESSAGE_OPTIONS_VALUE -> Unit
                    Media.MsgType.MEDIA_MESSAGE_UPDATE_UI_CONFIG_REPLY_VALUE -> Unit
                    Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE -> {
                        val req = Media.VideoFocusRequestNotification.newBuilder()
                            .mergeFrom(body, bodyOffset, bodyLen)
                            .build()
                        val wantNative = req.mode != Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED
                        if (wantNative) {
                            // Tapping the built-in "OpenDash-AA" Exit icon inside AA requests VIDEO_FOCUS_NATIVE,
                            // which would freeze the motorcycle TFT forever since NaviLite has no exit-to-dash command.
                            // Keep VIDEO_FOCUS_PROJECTED so AA continues streaming seamlessly!
                            Logger.d("aa-client: AA requested VIDEO_FOCUS_NATIVE (Exit icon); keeping VIDEO_FOCUS_PROJECTED")
                        }
                        val focus = Media.VideoFocusNotification.newBuilder()
                            .setMode(Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED)
                            .setUnsolicited(false)
                            .build()
                        sendProto(ssl, output, CHAN_VID, Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE, focus)
                    }
                }
            }
            CHAN_AU2 -> {
                when (type) {
                    Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                        val cfg = Media.Config.newBuilder()
                            .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                            .setMaxUnacked(16)
                            .addConfigurationIndices(0)
                            .build()
                        sendProto(ssl, output, CHAN_AU2, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfg)

                        // Match AapControlMedia: announce unsolicited audio focus gain on CHAN_CTR after audio sink setup
                        val audioFocus = Control.AudioFocusNotification.newBuilder()
                            .setFocusState(Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN)
                            .setUnsolicited(true)
                            .build()
                        sendProto(ssl, output, CHAN_CTR, Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_NOTIFICATION_VALUE, audioFocus)
                    }
                    Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                        val start = Media.Start.newBuilder().mergeFrom(body, bodyOffset, bodyLen).build()
                        audio2SessionId = start.sessionId
                        audio2Ackless = start.hasFlowControl() && start.flowControl == Media.Start.FlowControl.ACKLESS
                    }
                    Media.MsgType.MEDIA_MESSAGE_DATA_VALUE -> {
                        if (!audio2Ackless) {
                            val ack = Media.Ack.newBuilder()
                                .setSessionId(audio2SessionId)
                                .setAck(1)
                                .build()
                            sendProto(ssl, output, CHAN_AU2, Media.MsgType.MEDIA_MESSAGE_ACK_VALUE, ack)
                        }
                    }
                }
            }
            CHAN_NAV -> {
                handleNavigationStatusMessage(type, body, bodyOffset, bodyLen)
            }
        }
    }

    private fun handleNavigationStatusMessage(
        type: Int,
        body: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
    ) {
        runCatching {
            when (type) {
                NavigationStatus.MsgType.INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION_VALUE -> {
                    val pos = NavigationStatus.NavigationCurrentPosition.newBuilder()
                        .mergeFrom(body, bodyOffset, bodyLen)
                        .build()
                    if (pos.hasCurrentRoad()) {
                        val name = pos.currentRoad.name.trim()
                        if (name.isNotEmpty()) {
                            hasCurrentRoadFromPosition = true
                            reportRoadName(name)
                        }
                    }
                }
                NavigationStatus.MsgType.NEXTTURNDETAILS_VALUE -> {
                    val detail = NavigationStatus.NextTurnDetail.newBuilder()
                        .mergeFrom(body, bodyOffset, bodyLen)
                        .build()
                    if (!hasCurrentRoadFromPosition && detail.hasRoad()) {
                        val name = detail.road.trim()
                        if (name.isNotEmpty()) {
                            reportRoadName(name)
                        }
                    }
                }
                NavigationStatus.MsgType.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE -> {
                    val status = NavigationStatus.NavigationClusterStatus.newBuilder()
                        .mergeFrom(body, bodyOffset, bodyLen)
                        .build()
                    val active = status.status == NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.ACTIVE ||
                        status.status == NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.REROUTING
                    if (!active) {
                        hasCurrentRoadFromPosition = false
                        reportRoadName("")
                    }
                }
                NavigationStatus.MsgType.INSTRUMENT_CLUSTER_STOP_VALUE -> {
                    hasCurrentRoadFromPosition = false
                    reportRoadName("")
                }
            }
        }.onFailure { t ->
            Log.w(TAG, "Failed to parse CHAN_NAV msg type=$type", t)
        }
    }

    private fun reportRoadName(roadName: String) {
        if (roadName == lastReportedRoadName) return
        lastReportedRoadName = roadName
        Logger.d("aa-client: nav road -> '${roadName.ifEmpty { "(cleared)" }}'")
        onRoadNameChanged?.invoke(roadName)
    }

    private fun buildServiceDiscoveryResponse(): Control.ServiceDiscoveryResponse {
        val codecRes = when {
            aaWidth >= 1920 -> Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1920x1080
            aaWidth >= 1280 -> Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720
            else -> Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480
        }
        val mw = marginWidth
        val mh = marginHeight
        val primaryVideoCfg = Control.Service.MediaSinkService.VideoConfiguration.newBuilder()
            .setCodecResolution(codecRes)
            .setFrameRate(Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30)
            .setDensity(aaDpi.coerceIn(120, 420))
            .setPixelAspectRatioE4(10000)
            .setMarginWidth(mw)
            .setMarginHeight(mh)
            .setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
            .apply {
                if (modernGal6) {
                    setUiConfig(buildUiConfig(mw, mh))
                }
            }
            .build()

        val fbMw = scaledMargin(mw, 800, aaWidth)
        val fbMh = scaledMargin(mh, 480, aaHeight)
        val fbDpi = ((aaDpi * 800.0) / aaWidth.coerceAtLeast(1)).roundToInt().coerceIn(120, 320)
        val fallbackVideoCfg = Control.Service.MediaSinkService.VideoConfiguration.newBuilder()
            .setCodecResolution(Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480)
            .setFrameRate(Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30)
            .setDensity(fbDpi)
            .setPixelAspectRatioE4(10000)
            .setMarginWidth(fbMw)
            .setMarginHeight(fbMh)
            .setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
            .apply {
                if (modernGal6) {
                    setUiConfig(buildUiConfig(fbMw, fbMh))
                }
            }
            .build()

        val sensorSvc = Control.Service.newBuilder()
            .setId(CHAN_SEN)
            .setSensorSourceService(
                Control.Service.SensorSourceService.newBuilder()
                    .addSensors(Control.Service.SensorSourceService.Sensor.newBuilder().setType(Sensors.SensorType.DRIVING_STATUS))
                    .addSensors(Control.Service.SensorSourceService.Sensor.newBuilder().setType(Sensors.SensorType.NIGHT)),
            )
            .build()

        val videoSvc = Control.Service.newBuilder()
            .setId(CHAN_VID)
            .setMediaSinkService(
                Control.Service.MediaSinkService.newBuilder()
                    .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                    .setAudioType(Media.AudioStreamType.NONE)
                    .setAvailableWhileInCall(true)
                    .addVideoConfigs(primaryVideoCfg)
                    .addVideoConfigs(fallbackVideoCfg),
            )
            .build()

        val inputSvc = Control.Service.newBuilder()
            .setId(CHAN_INP)
            .setInputSourceService(
                Control.Service.InputSourceService.newBuilder()
                    .setTouchscreen(
                        Control.Service.InputSourceService.TouchConfig.newBuilder()
                            .setWidth(aaWidth)
                            .setHeight(aaHeight),
                    )
                    .addAllKeycodesSupported(SUPPORTED_KEYCODES),
            )
            .build()

        val audio2Svc = Control.Service.newBuilder()
            .setId(CHAN_AU2)
            .setMediaSinkService(
                Control.Service.MediaSinkService.newBuilder()
                    .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                    .setAudioType(Media.AudioStreamType.SYSTEM)
                    .addAudioConfigs(
                        Media.AudioConfiguration.newBuilder()
                            .setSampleRate(16000)
                            .setNumberOfBits(16)
                            .setNumberOfChannels(1),
                    ),
            )
            .build()

        val mediaPlaybackSvc = Control.Service.newBuilder()
            .setId(CHAN_MPB)
            .setMediaPlaybackService(Control.Service.MediaPlaybackStatusService.newBuilder())
            .build()

        val navStatusSvc = Control.Service.newBuilder()
            .setId(CHAN_NAV)
            .setNavigationStatusService(
                Control.Service.NavigationStatusService.newBuilder()
                    .setMinimumIntervalMs(1000)
                    .setType(Control.Service.NavigationStatusService.ClusterType.ImageCodesOnly),
            )
            .build()

        val vehicleId = "pillion-motorcycle-aa-moto"
        return Control.ServiceDiscoveryResponse.newBuilder()
            .setMake("Yamaha")
            .setModel("NaviLite TFT")
            .setYear("2026")
            .setVehicleId(vehicleId)
            .setHeadUnitMake("OpenDash-AA")
            .setHeadUnitModel("OpenDash-AA Direct")
            .setHeadUnitSoftwareBuild("1")
            .setHeadUnitSoftwareVersion("1.0.0")
            .setDriverPosition(Control.DriverPosition.DRIVER_POSITION_RIGHT)
            .setCanPlayNativeMediaDuringVr(false)
            .setHideProjectedClock(false)
            .setSessionConfiguration(0)
            .setDisplayName("OpenDash-AA")
            .setHeadunitInfo(
                Common.HeadUnitInfo.newBuilder()
                    .setMake("Yamaha")
                    .setModel("NaviLite TFT")
                    .setYear("2026")
                    .setVehicleId(vehicleId)
                    .setHeadUnitMake("OpenDash-AA")
                    .setHeadUnitModel("OpenDash-AA Direct")
                    .setHeadUnitSoftwareBuild("1")
                    .setHeadUnitSoftwareVersion("1.0.0")
                    .setVehicleType(VEHICLE_TYPE_MOTORCYCLE),
            )
            .addServices(sensorSvc)
            .addServices(videoSvc)
            .addServices(inputSvc)
            .addServices(audio2Svc)
            .addServices(mediaPlaybackSvc)
            .addServices(navStatusSvc)
            .build()
    }

    private fun buildUiConfig(mw: Int, mh: Int): Media.UiConfig =
        Media.UiConfig.newBuilder()
            .setMargins(
                Media.Insets.newBuilder()
                    .setLeft(mw / 2)
                    .setRight(mw / 2)
                    .setTop(mh / 2)
                    .setBottom(mh / 2),
            )
            .build()

    private fun sendVideoAck(ssl: AaSslSession, output: OutputStream) {
        val ack = Media.Ack.newBuilder()
            .setSessionId(videoSessionId)
            .setAck(1)
            .build()
        sendProto(ssl, output, CHAN_VID, Media.MsgType.MEDIA_MESSAGE_ACK_VALUE, ack)
    }

    private fun sendProto(ssl: AaSslSession, output: OutputStream, channel: Int, type: Int, proto: Message) {
        val isControlMsg = type in 1..26
        val flags = if (channel != CHAN_CTR && isControlMsg) 0x0f else 0x0b
        ssl.sendEncrypted(output, channel, flags, type, proto.toByteArray())
    }

    /** Extract Annex-B H.264 SPS (NAL 7) and PPS (NAL 8) so `MediaFormat` gets `csd-0` & `csd-1` up front. */
    private fun extractParameterSets(data: ByteArray, offset: Int, length: Int) {
        val end = offset + length
        var i = findStartCodeIndex(data, offset, end)
        while (i >= 0) {
            val scLen = if (i + 3 < end && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) 4 else 3
            val nalHdrIdx = i + scLen
            val next = findStartCodeIndex(data, nalHdrIdx, end)
            val nalEnd = if (next >= 0) next else end
            if (nalHdrIdx < nalEnd) {
                val nalType = data[nalHdrIdx].toInt() and 0x1F
                if (nalType == 7) {
                    cachedSps = data.copyOfRange(i, nalEnd)
                } else if (nalType == 8) {
                    cachedPps = data.copyOfRange(i, nalEnd)
                }
            }
            i = next
        }
    }

    private fun findStartCodeIndex(buf: ByteArray, from: Int, end: Int): Int {
        var i = from
        while (i + 3 <= end) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) {
                if (buf[i + 2].toInt() == 1) return i
                if (i + 4 <= end && buf[i + 2].toInt() == 0 && buf[i + 3].toInt() == 1) return i
            }
            i++
        }
        return -1
    }

    private fun ensureDecoderStarted(outputSurface: Surface) {
        synchronized(decoderLock) {
            if (decoder != null) return
            val w = activeCodecWidth
            val h = activeCodecHeight

            // 2-tier configure ladder: try low-latency hints first, fallback to clean baseline format
            var configuredCodec: MediaCodec? = null
            for (withOptionalHints in booleanArrayOf(true, false)) {
                val candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
                    cachedSps?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                    cachedPps?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
                    if (withOptionalHints) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 30)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    }
                }
                try {
                    candidate.configure(format, outputSurface, null, 0)
                    candidate.start()
                    configuredCodec = candidate
                    break
                } catch (t: Throwable) {
                    runCatching { candidate.release() }
                    if (!withOptionalHints) throw t
                    Logger.d("aa-client: decoder rejected optional low-latency keys; falling back to baseline MediaFormat")
                }
            }

            val codec = checkNotNull(configuredCodec)
            decoder = codec
            decoderRunning = true

            // Dedicated output drain thread: Android Auto stops sending H.264 frames when the screen is static,
            // so we MUST drain MediaCodec output asynchronously instead of only after queueInputBuffer!
            val outThread = Thread({
                val info = MediaCodec.BufferInfo()
                while (decoderRunning) {
                    val outIdx = try {
                        codec.dequeueOutputBuffer(info, 30_000L)
                    } catch (_: Throwable) {
                        break
                    }
                    when {
                        outIdx >= 0 -> {
                            val render = info.size > 0
                            runCatching { codec.releaseOutputBuffer(outIdx, render) }
                            if (render) {
                                val count = decodedFrames.incrementAndGet()
                                if (count == 1L) {
                                    Logger.d("aa-client: first AA H.264 frame decoded and rendered!")
                                    _statusText.value = "AA: Live (${activeCodecWidth}×${activeCodecHeight} @ ${aaDpi} DPI)"
                                }
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            runCatching {
                                Logger.d("aa-client: MediaCodec output format=${codec.outputFormat}")
                            }
                        }
                    }
                }
            }, "pillion-aa-codec-out").apply {
                isDaemon = true
                start()
            }
            decoderOutputThread = outThread
            Logger.d("aa-client: Hardware H.264 MediaCodec started (${w}x${h})")
        }
    }

    private fun feedDecoder(data: ByteArray, offset: Int, length: Int, isCodecConfig: Boolean) {
        val codec = synchronized(decoderLock) { decoder } ?: return
        try {
            var inIdx = codec.dequeueInputBuffer(20_000L)
            var retries = 0
            while (inIdx < 0 && retries < 3 && decoderRunning) {
                inIdx = codec.dequeueInputBuffer(15_000L)
                retries++
            }
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val copyLen = length.coerceAtMost(inBuf.remaining())
                    inBuf.put(data, offset, copyLen)
                    val bufFlags = if (isCodecConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                    val ptsUs = SystemClock.elapsedRealtime() * 1000L
                    codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, bufFlags)
                }
            }
        } catch (t: Throwable) {
            Logger.e("aa-client: MediaCodec feed error; resetting decoder", t)
            releaseDecoder()
        }
    }

    private fun releaseDecoder() {
        val outThread: Thread?
        val oldCodec: MediaCodec?
        synchronized(decoderLock) {
            decoderRunning = false
            outThread = decoderOutputThread
            decoderOutputThread = null
            oldCodec = decoder
            decoder = null
        }
        outThread?.let { runCatching { it.join(250L) } }
        oldCodec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
    }

    private fun closeActiveTransport(sendByeBye: Boolean) {
        activeOutboundQueue?.close()
        activeOutboundQueue = null
        val ssl = activeSsl
        val out = activeOutput
        activeSsl = null
        activeOutput = null
        if (sendByeBye && ssl != null && out != null) {
            runCatching {
                val bye = Control.ByeByeRequest.newBuilder()
                    .setReason(Control.ByeByeReason.USER_SELECTION)
                    .build()
                sendProto(ssl, out, CHAN_CTR, Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE, bye)
            }
        }
        activeSocket?.let { runCatching { it.close() } }
        activeSocket = null
    }

    private data class VersionReply(val major: Int, val minor: Int, val status: Int) {
        val accepted: Boolean get() = status != Common.MessageStatus.STATUS_NO_COMPATIBLE_VERSION_VALUE
    }

    private fun readVersionResponse(input: InputStream): VersionReply {
        val hdr = ByteArray(4)
        while (true) {
            AaSslSession.readFully(input, hdr, 0, 4)
            val chan = hdr[0].toInt() and 0xFF
            val flags = hdr[1].toInt() and 0xFF
            val bodyLen = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
            if ((flags and FLAG_FIRST) != 0 && (flags and FLAG_LAST) == 0) {
                AaSslSession.readFully(input, ByteArray(4), 0, 4)
            }
            if (bodyLen < 2 || bodyLen > 16384) throw IOException("Invalid pre-TLS frame length=$bodyLen")
            val body = ByteArray(bodyLen)
            AaSslSession.readFully(input, body, 0, bodyLen)
            val msgType = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            if (chan == 0 && msgType == Control.ControlMsgType.MESSAGE_VERSION_RESPONSE_VALUE && bodyLen >= 8) {
                val major = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                val minor = ((body[4].toInt() and 0xFF) shl 8) or (body[5].toInt() and 0xFF)
                val rawStatus = ((body[6].toInt() and 0xFF) shl 8) or (body[7].toInt() and 0xFF)
                val signedStatus = if (rawStatus >= 0x8000) rawStatus - 0x10000 else rawStatus
                return VersionReply(major, minor, signedStatus)
            }
            Logger.d("aa-client: ignoring non-version pre-TLS frame ch=$chan type=$msgType len=$bodyLen")
        }
    }

    private class FragmentRun(declaredTotal: Int, val isControl: Boolean) {
        val buffer = ByteArrayOutputStream(declaredTotal.coerceIn(256, 256 * 1024))
    }

    companion object {
        private const val TAG = "PillionAA-Client"
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 5277

        private const val VERSION_READ_TIMEOUT_MS = 3_500
        private const val KEEPALIVE_INTERVAL_MS = 5_000L
        private const val EXIT_ICON_RECOVERY_WINDOW_MS = 8_000L

        private const val CHAN_CTR = 0
        private const val CHAN_SEN = 1
        private const val CHAN_VID = 2
        private const val CHAN_INP = 3
        private const val CHAN_AU2 = 5
        private const val CHAN_MPB = 9
        private const val CHAN_NAV = 10

        private const val FLAG_FIRST = 0x01
        private const val FLAG_LAST = 0x02
        private const val FLAG_CONTROL = 0x04

        private const val VIDEO_MAX_UNACKED = 4
        private const val VEHICLE_TYPE_MOTORCYCLE = 3
        private const val KEYCODE_ROTARY_CONTROLLER = 65536

        private val SUPPORTED_KEYCODES = listOf(
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_SEARCH,
            KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_MINUS,
            KEYCODE_ROTARY_CONTROLLER,
        ).distinct().sorted()

        private fun evenMargin(v: Int): Int = ((v.coerceAtLeast(0) + 1) / 2) * 2

        private fun scaledMargin(margin: Int, targetDim: Int, baseDim: Int): Int {
            if (margin <= 0 || baseDim <= 0 || targetDim == baseDim) return evenMargin(margin)
            return evenMargin(((margin.toDouble() * targetDim) / baseDim).roundToInt())
        }

        /**
         * Compute exact symmetric even `(marginWidth, marginHeight)` inside `[aaW] × [aaH]` so the
         * active Android Auto region matches `[usableW] × [usableH]` aspect ratio with square pixels.
         */
        fun computeAspectMatchedMargins(
            aaW: Int,
            aaH: Int,
            usableW: Int,
            usableH: Int,
        ): Pair<Int, Int> {
            if (usableW <= 0 || usableH <= 0) return 0 to 0
            val aaAspect = aaW.toDouble() / aaH.toDouble()
            val targetAspect = usableW.toDouble() / usableH.toDouble()
            return if (targetAspect >= aaAspect) {
                val activeH = ((aaW.toDouble() / targetAspect).roundToInt() / 2) * 2
                val mh = (aaH - activeH).coerceIn(0, aaH - 200)
                0 to evenMargin(mh)
            } else {
                val activeW = ((aaH.toDouble() * targetAspect).roundToInt() / 2) * 2
                val mw = (aaW - activeW).coerceIn(0, aaW - 200)
                evenMargin(mw) to 0
            }
        }

        private fun buildVersionRequest(major: Int, minor: Int): ByteArray =
            AaSslSession.buildCleartextAapFrame(
                channel = CHAN_CTR,
                flags = 0x03,
                type = Control.ControlMsgType.MESSAGE_VERSION_REQUEST_VALUE,
                payload = byteArrayOf(
                    ((major ushr 8) and 0xFF).toByte(),
                    (major and 0xFF).toByte(),
                    ((minor ushr 8) and 0xFF).toByte(),
                    (minor and 0xFF).toByte(),
                ),
            )
    }
}
