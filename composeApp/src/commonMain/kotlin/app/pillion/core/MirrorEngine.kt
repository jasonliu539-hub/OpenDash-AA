package app.pillion.core

import app.pillion.protocol.FRAME_TYPE_PHONE
import app.pillion.protocol.NaviLiteCodec
import app.pillion.protocol.PDT_POINTER
import app.pillion.protocol.ServiceType
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Orchestrates a mirroring session: connect -> handshake -> stream screen frames -> report state.
 * Depends only on [ByteChannel] and [ScreenSource] (DIP) — knows nothing about RFCOMM, EASession,
 * MediaProjection or ReplayKit, so the same engine drives both platforms.
 */
class MirrorEngine(
    private val channel: ByteChannel,
    private val screen: ScreenSource,
    private val maxFps: Int = 15,
    private val imageType: Int = 3, // NAVIGATION_EXPANDED
    // VD / off-screen AA can start before the bike is powered on; MediaProjection keeps fail-fast semantics.
    private val retryInitialConnection: Boolean = false,
    // When false (Pillion AA mode), passive peer disconnect (ignition off / EOF) stops immediately without reconnecting.
    private val reconnectOnDrop: Boolean = true,
    // Off-screen AA & 1:1 native pipelines have no MediaProjection token deadline: handshake FIRST
    // so the exact native viewport (480x234 vs 480x240) is configured before rendering frame #1!
    private val startScreenAfterHandshake: Boolean = false,
    private val fixedViewportOverride: DashSize? = null,
    private val onViewportResolved: ((resolved: DashSize, ccuPartNumber: String) -> Unit)? = null,
    private val onDashCommand: ((serviceType: Int, payload: ByteArray) -> Unit)? = null,
    private val onPassiveDisconnect: (() -> Unit)? = null,
) {
    private val _state = MutableStateFlow<MirrorState>(MirrorState.Idle)
    val state: StateFlow<MirrorState> = _state.asStateFlow()

    private val minIntervalMs: Long = if (maxFps in 1..59) 1000L / maxFps else 0L
    private val writeLock = Any()
    private var job: Job? = null
    @Volatile private var running = false
    @Volatile private var streamingActive = false
    @Volatile private var lastFrameKb = 0
    @Volatile private var lastRoadName = ""
    private var seq = 1

    fun start(scope: CoroutineScope) {
        if (job != null) return
        running = true
        _state.value = MirrorState.Connecting
        job = scope.launch(Dispatchers.Default) {
            try {
                var screenStarted = false
                if (!startScreenAfterHandshake) {
                    // Start capture FIRST: a MediaProjection token goes stale if the virtual display
                    // isn't created promptly, so we must not defer it behind the Bluetooth handshake.
                    Logger.d("session: starting screen capture")
                    screen.start()
                    screenStarted = true
                }
                // Reconnect loop: the dash can drop the Bluetooth link on its own (e.g. some dashes
                // terminate it when the phone locks — HCI peer-terminated), which breaks the RFCOMM
                // write mid-stream. Rather than failing the whole session, re-open + re-handshake and
                // resume, so a drop is a brief reconnect instead of a dead session. Only stop() ends it.
                var connectedOnce = false
                var initialFailures = 0
                while (running) {
                    try {
                        _state.value = MirrorState.Connecting
                        if (!running) break
                        Logger.d("session: connecting transport")
                        channel.open()
                        // Stop may arrive while a blocking RFCOMM connect is in progress.
                        // Never start a handshake on a transport opened after shutdown.
                        if (!running) break
                        val reader = FrameReader(channel)
                        Logger.d("session: handshake")
                        val handshakeResult = performHandshakeWithPartNumber(reader)
                        if (!running) break
                        val targetSize = fixedViewportOverride ?: handshakeResult.first
                        Logger.d("session: ccu=${handshakeResult.second} negotiated=${handshakeResult.first.width}x${handshakeResult.first.height} target=${targetSize.width}x${targetSize.height}")
                        onViewportResolved?.invoke(targetSize, handshakeResult.second)
                        screen.resizeOutput(targetSize.width, targetSize.height)
                        if (!screenStarted) {
                            Logger.d("session: starting native off-screen source at ${targetSize.width}x${targetSize.height}")
                            screen.start()
                            screenStarted = true
                        }
                        if (!connectedOnce && initialFailures > 0) {
                            Logger.d("session: CCU connected after $initialFailures initial failure(s)")
                        }
                        connectedOnce = true
                        seq = 1 // fresh sequence per (re)connect, matching a new session
                        if (lastRoadName.isNotEmpty()) {
                            sendRoadNameFrame(lastRoadName)
                        }
                        Logger.d("session: streaming")
                        streamLoop(reader)
                    } catch (t: Throwable) {
                        streamingActive = false
                        if (!running) break
                        if (!connectedOnce && !retryInitialConnection) {
                            throw t // normal mirror: first failure remains fatal
                        }
                        if (connectedOnce && !reconnectOnDrop) {
                            Logger.d("session: peer disconnected passively (${t::class.simpleName}: ${t.message}); stopping session without reconnect")
                            running = false
                            _state.value = MirrorState.Idle
                            runCatching { onPassiveDisconnect?.invoke() }
                            break
                        }
                        if (!connectedOnce) {
                            initialFailures++
                            // An unpowered bike is expected in VD mode. Log the transition once,
                            // then only occasional milestones rather than every failed dial.
                            if (initialFailures == 1 || initialFailures % 10 == 0) {
                                Logger.d("session: waiting for CCU (initial attempt $initialFailures failed: ${t::class.simpleName})")
                            }
                        } else {
                            Logger.e("session dropped; reconnecting in ${RECONNECT_DELAY_MS}ms", t)
                        }
                        runCatching { channel.close() }
                        // Stop must end a pending initial-connect wait without a long join.
                        var remaining = RECONNECT_DELAY_MS
                        while (running && remaining > 0) {
                            val step = minOf(100L, remaining)
                            sleepMs(step)
                            remaining -= step
                        }
                    }
                }
            } catch (t: Throwable) {
                Logger.e("session failed", t)
                if (running) _state.value = MirrorState.Error(t.message ?: "connection lost")
            } finally {
                streamingActive = false
                running = false
                runCatching { screen.stop() }
                runCatching { channel.close() }
            }
        }
    }

    /**
     * FrameReader uses blocking socket reads, so a coroutine timeout cannot interrupt
     * a missing ESN_UPDATE / SEC_DATA response. Close RFCOMM from an independent timer:
     * this unblocks read(), allowing the existing reconnect loop to retry authentication.
     */
    private suspend fun performHandshakeWithPartNumber(reader: FrameReader): Pair<DashSize, String> = coroutineScope {
        val watchdog = launch(Dispatchers.Default) {
            delay(HANDSHAKE_TIMEOUT_MS)
            if (running) {
                Logger.e("session: HANDSHAKE_TIMEOUT after ${HANDSHAKE_TIMEOUT_MS}ms; reconnecting")
                runCatching { channel.close() }
            }
        }
        try {
            val handshake = Handshake(channel, reader)
            val size = handshake.perform()
            size to handshake.lastPartNumber
        } finally {
            watchdog.cancel()
        }
    }

    fun stop() {
        running = false
        streamingActive = false
        runCatching { channel.close() } // unblocks the blocking reader
        job = null
        _state.value = MirrorState.Idle
    }

    /**
     * Updates the Yamaha CCU bottom road-name bar via `CUR_ROAD_NAME_UPDATE` (svc=3).
     * Payload is raw UTF-8 (no length prefix), truncated cleanly at UTF-8 char boundaries to <= 64 bytes.
     */
    fun updateRoadName(roadName: String) {
        val cleaned = roadName.trim()
        if (cleaned == lastRoadName) return
        lastRoadName = cleaned
        if (!running || !streamingActive) return
        sendRoadNameFrame(cleaned)
    }

    private fun sendRoadNameFrame(roadName: String) {
        runCatching {
            val payload = encodeRoadNameUtf8(roadName)
            val frame = NaviLiteCodec.build(FRAME_TYPE_PHONE, ServiceType.ROAD, PDT_POINTER, payload)
            synchronized(writeLock) {
                channel.write(frame)
            }
        }
    }

    /**
     * Simulator-only test hook: asks the remote test receiver (`receiver.py`) over the wire to actively
     * sever its socket from the receiver side (simulating vehicle ignition-off / Bluetooth drop) WITHOUT
     * calling [stop] on the sender.
     */
    fun requestSimulatorPeerDisconnect(): Boolean {
        if (!running || !streamingActive) return false
        return runCatching {
            val frame = NaviLiteCodec.build(FRAME_TYPE_PHONE, SVC_SIM_IGNITION_OFF, PDT_POINTER, ByteArray(0))
            synchronized(writeLock) {
                channel.write(frame)
            }
            true
        }.getOrDefault(false)
    }

    private suspend fun streamLoop(reader: FrameReader) = coroutineScope {
        // FrameReader.next() is blocking I/O: dispatch inbound dashboard button commands immediately
        // on the reader coroutine and forward only IMAGE_ACK frames to the stop-and-wait sender.
        val incomingFrames = Channel<NaviFrameView>(Channel.BUFFERED)
        val receiverOutcome = object {
            @Volatile var closedByPeer: Throwable? = null
        }
        val receiver = launch(ioDispatcher) {
            try {
                while (running && isActive) {
                    val frame = reader.next()
                    if (frame.serviceType == ServiceType.IMAGE_ACK) {
                        incomingFrames.send(frame)
                    } else {
                        handleDashCommandFrame(frame)
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    receiverOutcome.closedByPeer = t
                    incomingFrames.close(t)
                }
            } finally {
                incomingFrames.close()
            }
        }
        streamingActive = true
        try {
        // Stop-and-wait: send the freshest frame, then block on its IMAGE_ACK before sending the
        // next, so exactly one frame is ever on the link. A sliding window (sending N+1 before N's
        // ACK returns) buffered a frame ahead and added a whole round-trip of latency on slower
        // dashes — visible as constant lag regardless of fps — which isn't worth the peak throughput.
        var lastSend = 0L
        var waitedForFrame = false
        var acks = 0
        var windowStart = nowMs()
        var ackMsTotal = 0L
        var ackMsMax = 0L
        var consecutiveTimeouts = 0
        while (running) {
            receiverOutcome.closedByPeer?.let { throw it }
            val jpeg = screen.latestFrame()
            if (jpeg == null) {
                if (!waitedForFrame) {
                    Logger.d("session: waiting for first screen frame")
                    waitedForFrame = true
                }
                sleepMs(15)
                continue
            }
            if (minIntervalMs > 0L) {
                val wait = minIntervalMs - (nowMs() - lastSend)
                if (wait > 0L) sleepMs(wait)
            }
            receiverOutcome.closedByPeer?.let { throw it }
            val sentAt = nowMs()
            lastSend = sentAt
            val sentSeq = seq and 0xffff
            sendImage(jpeg)
            lastFrameKb = jpeg.size / 1024
            if (seq == 2) Logger.d("session: first image sent (${jpeg.size} bytes)")
            // Match only this image's ACK. A late or malformed ACK must not unblock a later image,
            // and unrelated messages must not restart the 2-second deadline.
            val acknowledged = awaitImageAck(
                incomingFrames = incomingFrames,
                expectedSeq = sentSeq,
                timeoutMs = ACK_TIMEOUT_MS,
                onIgnoredAck = { ignored ->
                    Logger.d("session: ignoring IMAGE_ACK expected=$sentSeq actual=${ignored ?: "malformed"}")
                },
                onOtherFrame = { frame ->
                    handleDashCommandFrame(frame)
                },
            )
            if (!running) break
            if (!acknowledged) {
                consecutiveTimeouts++
                if (consecutiveTimeouts == 1 || consecutiveTimeouts % 10 == 0) {
                    Logger.e("session: IMAGE_ACK_TIMEOUT seq=$sentSeq after ${ACK_TIMEOUT_MS}ms (consecutive=$consecutiveTimeouts)")
                }
                continue // Send the freshest image without reopening a healthy RFCOMM link.
            }
            if (consecutiveTimeouts > 0) {
                Logger.d("session: IMAGE_ACK recovered seq=$sentSeq after $consecutiveTimeouts timeout(s)")
                consecutiveTimeouts = 0
            }
            val ackMs = nowMs() - sentAt
            ackMsTotal += ackMs
            if (ackMs > ackMsMax) ackMsMax = ackMs
            acks++
            val elapsed = nowMs() - windowStart
            if (elapsed >= 1000) {
                val avgAckMs = if (acks > 0) ackMsTotal / acks else 0L
                Logger.d("session: $acks fps, $lastFrameKb KB/frame, ack ${avgAckMs}ms avg/${ackMsMax}ms max")
                _state.value = MirrorState.Streaming(acks * 1000.0 / elapsed, lastFrameKb)
                acks = 0
                ackMsTotal = 0L
                ackMsMax = 0L
                windowStart = nowMs()
            }
        }
        } finally {
            streamingActive = false
            // Closing the transport is essential: cancelling a coroutine alone cannot unblock
            // a socket InputStream.read() on all Android Bluetooth implementations.
            runCatching { channel.close() }
            receiver.cancel()
            incomingFrames.cancel()
        }
    }

    private fun handleDashCommandFrame(frame: NaviFrameView) {
        // Dispatch to app callbacks FIRST (before acquiring writeLock for protocol ACKs) so
        // handlebar +/- double-tap detection never suffers socket-write jitter behind a JPEG frame.
        runCatching { onDashCommand?.invoke(frame.serviceType, frame.payload) }
        when (frame.serviceType) {
            // Yamaha CCU locks out subsequent +/- handlebar presses until the phone replies with
            // MAP_ZOOM_LEVEL_UPDATE (svc=14). Keep current strictly between min and max so both
            // NEXT and PREVIOUS track skips stay permanently unlocked.
            ServiceType.ZOOM_IN_REQUEST,
            ServiceType.ZOOM_OUT_REQUEST -> {
                runCatching {
                    val ack = NaviLiteCodec.build(
                        FRAME_TYPE_PHONE,
                        ServiceType.ZOOM,
                        PDT_POINTER,
                        Handshake.DEFAULT_ZOOM_PAYLOAD,
                    )
                    synchronized(writeLock) {
                        channel.write(ack)
                    }
                }
            }
            // When the dash enters/returns to the navigation image screen (contentType=1),
            // refresh nav status, GPS, app setting, and zoom level per NaviLite protocol.
            ServiceType.START_CONTENT_UPDATE -> {
                val contentType = frame.payload.firstOrNull()?.toInt()?.and(0xFF)
                if (contentType == CONTENT_TYPE_NAVI_IMAGE) {
                    runCatching {
                        synchronized(writeLock) {
                            for ((svc, pdt, payload) in Handshake.NAVI_IMAGE_REFRESH_BURST) {
                                channel.write(NaviLiteCodec.build(FRAME_TYPE_PHONE, svc, pdt, payload))
                            }
                            if (lastRoadName.isNotEmpty()) {
                                channel.write(
                                    NaviLiteCodec.build(
                                        FRAME_TYPE_PHONE,
                                        ServiceType.ROAD,
                                        PDT_POINTER,
                                        encodeRoadNameUtf8(lastRoadName),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun sendImage(jpeg: ByteArray) {
        val payload = ByteArray(3 + jpeg.size)
        payload[0] = imageType.toByte()
        payload[1] = (seq and 0xff).toByte()
        payload[2] = ((seq ushr 8) and 0xff).toByte()
        jpeg.copyInto(payload, 3)
        seq++
        val frame = NaviLiteCodec.build(FRAME_TYPE_PHONE, ServiceType.IMAGE, PDT_POINTER, payload)
        synchronized(writeLock) {
            channel.write(frame)
        }
    }

    companion object {
        /** Simulator-only test frame instructing `receiver.py` to close its socket from the peer side. */
        const val SVC_SIM_IGNITION_OFF = 254

        /** Wait between a dropped link and a reconnect attempt (the dash needs a moment to settle). */
        private const val RECONNECT_DELAY_MS = 1500L
        private const val HANDSHAKE_TIMEOUT_MS = 5000L
        private const val ACK_TIMEOUT_MS = 2000L
        private const val CONTENT_TYPE_NAVI_IMAGE = 1
    }
}

/** Returns only for the expected IMAGE_ACK or its deadline; closed transports propagate to reconnect. */
internal suspend fun awaitImageAck(
    incomingFrames: ReceiveChannel<NaviFrameView>,
    expectedSeq: Int,
    timeoutMs: Long,
    onOtherFrame: (NaviFrameView) -> Unit = {},
    onIgnoredAck: (Int?) -> Unit = {},
): Boolean = withTimeoutOrNull(timeoutMs) {
    var matched = false
    while (!matched) {
        val incoming = incomingFrames.receiveCatching().getOrThrow()
        if (incoming.serviceType == ServiceType.IMAGE_ACK) {
            val actual = imageAckSequence(incoming.payload)
            if (actual == expectedSeq) matched = true else onIgnoredAck(actual)
        } else {
            onOtherFrame(incoming)
        }
    }
    matched
} == true

/** IMAGE_ACK echoes the JPEG's 16-bit little-endian sequence number. */
internal fun imageAckSequence(payload: ByteArray): Int? =
    if (payload.size >= 2) (payload[0].toInt() and 0xff) or ((payload[1].toInt() and 0xff) shl 8)
    else null

/**
 * Encodes [roadName] as raw UTF-8 capped at [maxBytes] (64 bytes per NaviLite `CUR_ROAD_NAME_UPDATE` spec)
 * without splitting multi-byte UTF-8 characters (e.g. Traditional Chinese).
 */
internal fun encodeRoadNameUtf8(roadName: String, maxBytes: Int = 64): ByteArray {
    if (roadName.isEmpty() || maxBytes <= 0) return ByteArray(0)
    val full = roadName.encodeToByteArray()
    if (full.size <= maxBytes) return full
    var end = maxBytes
    // Walk back past any UTF-8 continuation bytes (10xxxxxx) and the incomplete leading byte.
    while (end > 0 && (full[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    return full.copyOf(end)
}
