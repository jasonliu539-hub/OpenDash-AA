package app.pillion.android

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import app.pillion.MainActivity
import app.pillion.android.aa.AaDashScreenSource
import app.pillion.android.aa.AaServerAccessibilityService
import app.pillion.core.AaCursorZone
import app.pillion.core.AaDockFocusController
import app.pillion.core.AaNavigationEffect
import app.pillion.core.CastMode
import app.pillion.core.DashDpi
import app.pillion.core.DashMarginColor
import app.pillion.core.DashMargins
import app.pillion.core.DashResolution
import app.pillion.core.DashSize
import app.pillion.core.HandlebarButton
import app.pillion.core.HandlebarControlMode
import app.pillion.core.HandlebarCursorAction
import app.pillion.core.HandlebarDoubleTapDetector
import app.pillion.core.Logger
import app.pillion.core.MirrorEngine
import app.pillion.core.MirrorSettings
import app.pillion.core.MirrorState
import app.pillion.core.ScreenSource
import app.pillion.core.display.DashCommandLogEntry
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.IntPixelRect
import app.pillion.core.display.JpegEncodingPolicy
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.display.ViewportResolutionStrategy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Foreground service hosting the motorcycle dashboard session:
 * - Primary path (`EXTRA_AA_DIRECT = true`): All-in-one embedded Android Auto loopback client (`127.0.0.1:5277`)
 *   + off-screen `EGL14` 1:1 native renderer (`480×234` / `480×240`) + 1:1 Calibration Grid. Requires NO
 *   `MediaProjection` screen-recording dialog and runs cleanly with the phone screen turned off.
 * - Legacy paths preserved for backward compatibility.
 */
class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var engine: MirrorEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var aaDirectEnabled = true
    private var aaSource: AaDashScreenSource? = null
    @Volatile private var autoStartAaEnabled = true
    @Volatile private var autoStopAaOnExit = false
    @Volatile private var handlebarControlMode = HandlebarControlMode.AA_CURSOR
    @Volatile private var handlebarMediaEnabled = true
    @Volatile private var swapHandlebarMedia = false
    private val aaDockFocusController = AaDockFocusController()
    private val handlebarTapDetector = HandlebarDoubleTapDetector(scope) { action ->
        dispatchAaCursorAction(action)
    }
    @Volatile private var aaModeUsedInSession = false
    @Volatile private var autoStartAttemptedInSession = false
    @Volatile private var autoRestartAttemptedInSession = false
    @Volatile private var lastAutoStartRequestMs = 0L
    @Volatile private var lastAutoRestartRequestMs = 0L

    private var dashEnabled = false
    private var dashSource: DashStreamScreenSource? = null
    private var dashModeSource: DashModeScreenSource? = null
    private var screenReceiver: BroadcastReceiver? = null
    @Volatile private var dashPromotedAtMs = 0L
    @Volatile private var dashSawLockedKeyguard = false
    @Volatile private var promotionGeneration = 0L
    private var dashTarget: String? = null
    private var simEnabled = false
    private var simHost = MirrorSettings.DEFAULT_SIMULATOR_HOST
    private var simPort = MirrorSettings.DEFAULT_SIMULATOR_PORT
    private var ownsSession = false
    @Volatile private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_LIVE -> {
                applyLiveSettingsIntent(intent)
                return START_NOT_STICKY
            }
        }
        if (engine != null || _mode.value != CastMode.NONE) {
            if (!ownsSession) stopSelf(startId)
            return START_NOT_STICKY
        }
        ownsSession = true
        aaDirectEnabled = intent?.getBooleanExtra(EXTRA_AA_DIRECT, true) ?: true
        dashEnabled = intent?.getBooleanExtra(EXTRA_DASH_ENABLED, false) ?: false
        simEnabled = intent?.getBooleanExtra(EXTRA_SIM_ENABLED, false) ?: false
        simHost = intent?.getStringExtra(EXTRA_SIM_HOST) ?: MirrorSettings.DEFAULT_SIMULATOR_HOST
        simPort = intent?.getIntExtra(EXTRA_SIM_PORT, MirrorSettings.DEFAULT_SIMULATOR_PORT) ?: MirrorSettings.DEFAULT_SIMULATOR_PORT

        acquireWakeLock()
        _state.value = MirrorState.Connecting
        val quality = intent?.getIntExtra(EXTRA_QUALITY, 40) ?: 40
        val fps = intent?.getIntExtra(EXTRA_MAX_FPS, 15) ?: 15

        if (aaDirectEnabled) {
            _mode.value = CastMode.MIRROR
            startAaDirectSession(intent, fps)
        } else if (dashEnabled) {
            _mode.value = CastMode.DASH
            startDashSession(
                quality = quality,
                fps = fps,
                resolution = dashResolutionFrom(intent),
                component = intent?.getStringExtra(EXTRA_DASH_COMPONENT),
                dpi = DashDpi.snap(intent?.getIntExtra(EXTRA_DASH_DPI, DashDpi.DEFAULT) ?: DashDpi.DEFAULT),
                margins = DashMargins.clamped(
                    intent?.getIntExtra(EXTRA_MARGIN_LEFT, 0) ?: 0,
                    intent?.getIntExtra(EXTRA_MARGIN_BOTTOM, 0) ?: 0,
                ),
                marginColor = DashMarginColor.fromName(intent?.getStringExtra(EXTRA_MARGIN_COLOR)),
            )
        } else {
            _mode.value = CastMode.MIRROR
            startMirrorSession(quality, fps)
        }
        return START_NOT_STICKY
    }

    private fun startAaDirectSession(intent: Intent?, maxFps: Int) {
        try {
            startForegroundTyped(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start connectedDevice foreground service", t)
            fail("Foreground service unavailable: ${t.message}")
            return
        }

        val modelSpec = MotorcycleFleetRegistry.byIdOrDefault(intent?.getStringExtra(EXTRA_BIKE_MODEL_ID))
        val contentMode = runCatching {
            DashContentMode.valueOf(intent?.getStringExtra(EXTRA_CONTENT_MODE) ?: DashContentMode.ANDROID_AUTO.name)
        }.getOrDefault(DashContentMode.ANDROID_AUTO)

        val safeArea = extractSafeArea(intent)
        val aaDpi = (intent?.getIntExtra(EXTRA_AA_DPI, modelSpec.defaultAaDpi) ?: modelSpec.defaultAaDpi)
            .coerceIn(MirrorSettings.MIN_AA_DPI, MirrorSettings.MAX_AA_DPI)
        val jpegPolicy = extractJpegPolicy(intent)
        autoStartAaEnabled = intent?.getBooleanExtra(EXTRA_AUTO_START_AA, true) ?: true
        autoStopAaOnExit = intent?.getBooleanExtra(EXTRA_AUTO_STOP_AA, true) ?: true
        handlebarMediaEnabled = intent?.getBooleanExtra(EXTRA_HANDLEBAR_MEDIA_ENABLED, true) ?: true
        handlebarControlMode = HandlebarControlMode.fromName(
            intent?.getStringExtra(EXTRA_HANDLEBAR_CONTROL_MODE),
            fallback = if (handlebarMediaEnabled) HandlebarControlMode.AA_CURSOR else HandlebarControlMode.OFF,
        )
        swapHandlebarMedia = intent?.getBooleanExtra(EXTRA_SWAP_HANDLEBAR_MEDIA, false) ?: false
        aaModeUsedInSession = contentMode == DashContentMode.ANDROID_AUTO
        autoStartAttemptedInSession = false
        autoRestartAttemptedInSession = false
        lastAutoStartRequestMs = 0L
        lastAutoRestartRequestMs = 0L
        AaServerAccessibilityService.onDeveloperModeMissing = {
            _aaStatusText.value = "請先在 Android Auto 設定最下方連點「版本」10 次開啟開發人員模式"
        }

        val (initialViewport, fixedOverride) = when (val strategy = modelSpec.viewportStrategy) {
            is ViewportResolutionStrategy.Fixed ->
                strategy.viewport to DashSize(strategy.viewport.width, strategy.viewport.height)
            is ViewportResolutionStrategy.AutoByHandshake ->
                strategy.initialFallback to null
        }

        _resolvedViewport.value = if (fixedOverride != null) {
            "${fixedOverride.width}×${fixedOverride.height} (Locked 1:1)"
        } else {
            "${initialViewport.width}×${initialViewport.height} (Auto CCU)"
        }

        val source = AaDashScreenSource(
            context = applicationContext,
            initialViewport = initialViewport,
            initialSafeArea = safeArea,
            initialContentMode = contentMode,
            initialAaDpi = aaDpi,
            initialJpegPolicy = jpegPolicy,
            onAaServerNotListening = {
                maybeTriggerAaAutomation(AaServerAccessibilityService.TargetAction.START_SERVER)
            },
            onAaServerWedged = {
                maybeTriggerAaAutomation(AaServerAccessibilityService.TargetAction.RESTART_SERVER)
            },
            onAaServerClosed = {
                stopSessionAndReturnHome("aa_head_unit_server_closed")
            },
            onRoadNameChanged = { roadName ->
                engine?.updateRoadName(roadName)
            },
            dockHighlightSlotProvider = {
                if (handlebarControlMode == HandlebarControlMode.AA_CURSOR) {
                    aaDockFocusController.activeHighlightSlot()
                } else {
                    null
                }
            },
            isInAppDrawerProvider = {
                handlebarControlMode == HandlebarControlMode.AA_CURSOR &&
                    aaDockFocusController.currentZone == AaCursorZone.APP_DRAWER
            },
        )
        aaSource = source
        activeAaSource = source

        scope.launch {
            source.previewBitmap.collect { bmp ->
                _previewBitmap.value = bmp
            }
        }
        scope.launch {
            source.aaStatusText.collect { txt ->
                _aaStatusText.value = txt
            }
        }

        // Start AaDashScreenSource immediately (startScreenAfterHandshake = false) so Android Auto
        // projects live on the phone preview card right away without waiting for CCU handshake first;
        // once CCU handshakes, resizeOutput() reconfigures Pbuffer & AA margins natively with zero scaling!
        val transport = if (simEnabled) TcpByteChannel(simHost, simPort) else RfcommByteChannel()
        val mirror = MirrorEngine(
            channel = transport,
            screen = source,
            maxFps = maxFps,
            retryInitialConnection = true,
            reconnectOnDrop = false,
            startScreenAfterHandshake = false,
            fixedViewportOverride = fixedOverride,
            onViewportResolved = { resolved, ccuPart ->
                val modeTag = if (fixedOverride != null) "Locked 1:1" else ccuPart.ifBlank { "Auto 1:1" }
                _resolvedViewport.value = "${resolved.width}×${resolved.height} ($modeTag)"
            },
            onDashCommand = { svc, payload ->
                handleInboundDashCommand(svc, payload)
            },
            onPassiveDisconnect = {
                stopSessionAndReturnHome("vehicle_ignition_off_or_bt_drop")
            },
        )
        engine = mirror
        activeEngine = mirror
        scope.launch {
            mirror.state.collect { state ->
                _state.value = state
                when (state) {
                    is MirrorState.Streaming -> {
                        val vp = _resolvedViewport.value ?: ""
                        updateNotification("OpenDash-AA · $vp · ${state.kbPerFrame} KB")
                    }
                    is MirrorState.Error -> {
                        updateNotification(state.message)
                        stopSelf()
                    }
                    else -> {}
                }
            }
        }
        mirror.start(scope)
    }

    private fun maybeTriggerAaAutomation(action: AaServerAccessibilityService.TargetAction) {
        if (stopping || !autoStartAaEnabled) return
        val now = android.os.SystemClock.elapsedRealtime()
        when (action) {
            AaServerAccessibilityService.TargetAction.START_SERVER -> {
                // Limit to 1 automatic attempt per session so a phone without AA Developer Mode
                // never loops and hijacks the user's screen every 14 seconds.
                if (autoStartAttemptedInSession || now - lastAutoStartRequestMs < 14_000L) return
                autoStartAttemptedInSession = true
                lastAutoStartRequestMs = now
            }
            AaServerAccessibilityService.TargetAction.RESTART_SERVER -> {
                if (autoRestartAttemptedInSession || now - lastAutoRestartRequestMs < 18_000L) return
                autoRestartAttemptedInSession = true
                lastAutoRestartRequestMs = now
            }
            else -> return
        }
        Log.i(TAG, "Triggering Accessibility AA server automation: $action")
        AaServerAccessibilityService.requestToggleServer(
            context = applicationContext,
            action = action,
            returnToPillion = true,
        )
    }

    private fun stopSessionAndReturnHome(reason: String) {
        if (stopping) return
        Logger.d("session: auto-stopping and returning home (reason=$reason)")
        Log.i(TAG, "Stopping session and returning to Pillion AA home (reason=$reason)")
        notifyReturnHome()
        bringMainActivityToHome(applicationContext)
        stopSelf()
    }

    private fun handleInboundDashCommand(svc: Int, payload: ByteArray) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val hex = if (payload.isEmpty()) {
            "(0B)"
        } else {
            payload.take(24).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) } +
                if (payload.size > 24) " …" else ""
        }

        val actionSummary = when (svc) {
            NAVILITE_SVC_HANDLEBAR_PLUS,
            NAVILITE_SVC_HANDLEBAR_MINUS -> {
                val isPlus = svc == NAVILITE_SVC_HANDLEBAR_PLUS
                when (handlebarControlMode) {
                    HandlebarControlMode.OFF -> "Ignored (Handlebar control off)"
                    HandlebarControlMode.AA_CURSOR -> {
                        val btn = if (isPlus) HandlebarButton.UP_PLUS else HandlebarButton.DOWN_MINUS
                        handlebarTapDetector.onPress(btn, swapped = swapHandlebarMedia)
                    }
                    HandlebarControlMode.MEDIA_SKIP -> {
                        val nextTrack = if (isPlus) !swapHandlebarMedia else swapHandlebarMedia
                        val keyCode = if (nextTrack) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        val label = if (nextTrack) "NEXT_TRACK" else "PREVIOUS_TRACK"
                        dispatchSystemMediaKey(keyCode)
                        "Media -> $label"
                    }
                }
            }
            else -> "Observed CCU packet"
        }

        Logger.d("dash-cmd: [$ts] svc=$svc len=${payload.size} payload=$hex -> $actionSummary")
        val entry = DashCommandLogEntry(
            timestampText = ts,
            serviceId = svc,
            payloadHex = hex,
            payloadSize = payload.size,
            actionSummary = actionSummary,
        )
        synchronized(dashLogLock) {
            val updated = ArrayList<DashCommandLogEntry>(MAX_DASH_COMMAND_LOGS)
            updated.add(entry)
            val existing = _dashCommandLogs.value
            for (i in 0 until minOf(existing.size, MAX_DASH_COMMAND_LOGS - 1)) {
                updated.add(existing[i])
            }
            _dashCommandLogs.value = updated
        }
    }

    private fun dispatchAaCursorAction(action: HandlebarCursorAction) {
        val src = aaSource ?: return
        when (val effect = aaDockFocusController.onAction(action)) {
            is AaNavigationEffect.HighlightDockSlot -> {
                Logger.d("aa-cursor: highlight right-dock slot=${effect.slotIndex}")
            }
            is AaNavigationEffect.TapDockSlot -> {
                src.tapRightDockSlot(
                    slotIndex = effect.slotIndex,
                    focusDrawerAfterTap = effect.enterAppDrawer,
                )
                Logger.d("aa-cursor: tapped right-dock slot=${effect.slotIndex} enterDrawer=${effect.enterAppDrawer}")
            }
            is AaNavigationEffect.RotaryStep -> {
                src.handleAaRotaryDelta(effect.delta)
                Logger.d("aa-cursor: drawer rotary delta=${effect.delta}")
            }
            AaNavigationEffect.DrawerSelectAndReturnToDock -> {
                src.handleAaKeyClick(KeyEvent.KEYCODE_DPAD_CENTER)
                Logger.d("aa-cursor: drawer SELECT -> returned to RIGHT_DOCK")
            }
            AaNavigationEffect.BackAndReturnToDock -> {
                src.handleAaKeyClick(KeyEvent.KEYCODE_BACK)
                Logger.d("aa-cursor: BACK -> returned to RIGHT_DOCK")
            }
        }
    }

    private fun dispatchSystemMediaKey(keyCode: Int) {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val downTime = SystemClock.uptimeMillis()
        val downEvent = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        runCatching {
            audioManager.dispatchMediaKeyEvent(downEvent)
            val upTime = SystemClock.uptimeMillis().coerceAtLeast(downTime)
            val upEvent = KeyEvent(downTime, upTime, KeyEvent.ACTION_UP, keyCode, 0)
            audioManager.dispatchMediaKeyEvent(upEvent)
            Logger.d("media-key: dispatched keyCode=$keyCode musicActive=${audioManager.isMusicActive}")
        }.onFailure { t ->
            Log.w(TAG, "Failed to dispatch media key $keyCode", t)
        }
    }

    private fun applyLiveSettingsIntent(intent: Intent) {
        handlebarMediaEnabled = intent.getBooleanExtra(EXTRA_HANDLEBAR_MEDIA_ENABLED, handlebarMediaEnabled)
        val newMode = HandlebarControlMode.fromName(
            intent.getStringExtra(EXTRA_HANDLEBAR_CONTROL_MODE),
            fallback = handlebarControlMode,
        )
        if (newMode != handlebarControlMode) {
            handlebarTapDetector.cancel()
            aaDockFocusController.reset()
            handlebarControlMode = newMode
        }
        swapHandlebarMedia = intent.getBooleanExtra(EXTRA_SWAP_HANDLEBAR_MEDIA, swapHandlebarMedia)
        val source = aaSource ?: return
        val contentMode = runCatching {
            DashContentMode.valueOf(intent.getStringExtra(EXTRA_CONTENT_MODE) ?: source.contentMode.name)
        }.getOrDefault(source.contentMode)
        autoStartAaEnabled = intent.getBooleanExtra(EXTRA_AUTO_START_AA, autoStartAaEnabled)
        if (contentMode == DashContentMode.ANDROID_AUTO) {
            aaModeUsedInSession = true
            autoStartAttemptedInSession = false
            lastAutoStartRequestMs = 0L // allow fresh auto-start when user switches back to AA mode
        }
        autoStopAaOnExit = intent.getBooleanExtra(EXTRA_AUTO_STOP_AA, autoStopAaOnExit)
        val safeArea = extractSafeArea(intent)
        val aaDpi = intent.getIntExtra(EXTRA_AA_DPI, MirrorSettings.DEFAULT_AA_DPI)
            .coerceIn(MirrorSettings.MIN_AA_DPI, MirrorSettings.MAX_AA_DPI)
        val jpegPolicy = extractJpegPolicy(intent)
        source.updateLiveSettings(
            newContentMode = contentMode,
            newSafeArea = safeArea,
            newAaDpi = aaDpi,
            newJpegPolicy = jpegPolicy,
        )
    }

    private fun extractSafeArea(intent: Intent?): DisplaySafeArea {
        val rawLeft = intent?.getIntExtra(EXTRA_SAFE_LEFT_PX, DisplaySafeArea.DEFAULT_LEFT_SAFE_PX)
            ?: DisplaySafeArea.DEFAULT_LEFT_SAFE_PX
        val leftPx = DisplaySafeArea.snapLeftSafePx(rawLeft)
        return DisplaySafeArea.NONE.withLeftSafeWidth(leftPx)
    }

    private fun extractJpegPolicy(intent: Intent?): JpegEncodingPolicy {
        val hi = (intent?.getIntExtra(EXTRA_STATIC_JPEG_Q, JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY)
            ?: JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY).coerceIn(60, 96)
        val lo = (intent?.getIntExtra(EXTRA_DYNAMIC_JPEG_Q, JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY)
            ?: JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY).coerceIn(25, hi)
        val mid = ((hi + lo) / 2).coerceIn(lo, hi)
        val micro = ((hi * 3 + lo) / 4).coerceIn(mid, hi)
        return JpegEncodingPolicy(
            staticHighQuality = hi,
            microMotionQuality = micro,
            mediumMotionQuality = mid,
            fastMotionQuality = lo,
        )
    }

    private fun startMirrorSession(quality: Int, fps: Int) {
        val data = resultData
        if (resultCode == 0 || data == null) {
            fail("Screen capture not granted — tap Start again")
            return
        }
        try {
            startForegroundTyped(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: SecurityException) {
            resultCode = 0; resultData = null
            fail("Screen capture expired — tap Start again")
            return
        }
        val projection = try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "MediaProjection failed", t)
            null
        } finally {
            resultCode = 0; resultData = null
        }
        if (projection == null) {
            fail("Screen capture denied")
            return
        }
        runEngine(MediaProjectionScreenSource(this, projection, quality) {
            if (!stopping && _mode.value == CastMode.MIRROR) {
                engine?.stop()
                stopSelf()
            }
        }, fps)
    }

    private fun startDashSession(
        quality: Int,
        fps: Int,
        resolution: DashResolution,
        component: String?,
        dpi: Int,
        margins: DashMargins,
        marginColor: DashMarginColor,
    ) {
        if (component.isNullOrBlank()) {
            fail("Select an app to display in Settings")
            return
        }
        try {
            startForegroundTyped(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (t: Throwable) {
            fail("VD foreground service unavailable")
            return
        }
        val source = DashStreamScreenSource(this, dpi, margins, marginColor)
        dashSource = source
        val modeSource = DashModeScreenSource(source)
        dashModeSource = modeSource
        dashTarget = component
        registerDashScreenReceiver()
        runEngine(modeSource, fps, retryInitialConnection = true)
        scope.launch(Dispatchers.IO) {
            runCatching { DashHelper.ensureRunning(this@CaptureService, quality, resolution, preferExisting = true) }
                .onSuccess {
                    if (!stopping && _mode.value == CastMode.DASH) {
                        DashHelper.startWatchdog(this@CaptureService, quality, resolution)
                        val power = getSystemService(PowerManager::class.java)
                        if (power?.isInteractive == false && dashPromotedAtMs == 0L) promoteDash("already asleep at Start")
                    }
                }
                .onFailure {
                    if (!stopping) {
                        Log.e(TAG, "VD helper failed", it)
                        fail(it.message ?: "VD helper unavailable")
                    }
                }
        }
    }

    private fun registerDashScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                scope.launch(Dispatchers.IO) {
                    if (stopping || _mode.value != CastMode.DASH) return@launch
                    when (action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            val promoted = dashPromotedAtMs
                            if (promoted == 0L) promoteDash("SCREEN_OFF")
                            else if (System.currentTimeMillis() - promoted >= PROMOTE_GRACE_MS) {
                                demoteDash("POWER during PROMOTE")
                            }
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            val promoted = dashPromotedAtMs
                            if (promoted != 0L) {
                                val age = System.currentTimeMillis() - promoted
                                if (age >= PROMOTE_GRACE_MS) demoteDash("SCREEN_ON")
                                else {
                                    val generation = promotionGeneration
                                    delay(PROMOTE_GRACE_MS - age + 150L)
                                    if (generation == promotionGeneration && dashPromotedAtMs != 0L &&
                                        dashSawLockedKeyguard && !isKeyguardLockedNow()
                                    ) {
                                        demoteDash("unlock settled")
                                    }
                                }
                            }
                        }
                        Intent.ACTION_USER_PRESENT -> demoteDash("USER_PRESENT", force = true)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        screenReceiver = receiver
    }

    private fun isKeyguardLockedNow(): Boolean {
        val manager = getSystemService(KeyguardManager::class.java) ?: return false
        return manager.isKeyguardLocked || manager.isDeviceLocked
    }

    @Synchronized
    private fun promoteDash(reason: String) {
        if (stopping || dashPromotedAtMs != 0L || _mode.value != CastMode.DASH) return
        val component = dashTarget ?: return
        dashPromotedAtMs = System.currentTimeMillis()
        val generation = ++promotionGeneration
        dashSawLockedKeyguard = isKeyguardLockedNow()
        dashModeSource?.promote(component)
        scope.launch(Dispatchers.IO) {
            delay(250L)
            if (generation == promotionGeneration && isKeyguardLockedNow()) dashSawLockedKeyguard = true
        }
        scope.launch(Dispatchers.IO) {
            delay(PROMOTE_GRACE_MS + 150L)
            if (generation != promotionGeneration || stopping) return@launch
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive
            if (interactive == false) demoteDash("post-promote sleep recovery")
        }
    }

    @Synchronized
    private fun demoteDash(reason: String, force: Boolean = false) {
        if (stopping || (!force && dashPromotedAtMs == 0L)) return
        dashPromotedAtMs = 0L
        promotionGeneration++
        dashSawLockedKeyguard = false
        dashModeSource?.demote()
    }

    private fun runEngine(
        screen: ScreenSource,
        maxFps: Int,
        retryInitialConnection: Boolean = false,
    ) {
        val transport = if (simEnabled) TcpByteChannel(simHost, simPort) else RfcommByteChannel()
        val mirror = MirrorEngine(transport, screen, maxFps, retryInitialConnection = retryInitialConnection)
        engine = mirror
        scope.launch {
            mirror.state.collect { state ->
                _state.value = state
                when (state) {
                    is MirrorState.Streaming -> updateNotification("Streaming — ${state.kbPerFrame} KB/frame")
                    is MirrorState.Error -> { updateNotification(state.message); stopSelf() }
                    else -> {}
                }
            }
        }
        mirror.start(scope)
    }

    private fun dashResolutionFrom(intent: Intent?): DashResolution {
        val width = intent?.getIntExtra(EXTRA_DASH_WIDTH, DashResolution.DEFAULT.width)
            ?: DashResolution.DEFAULT.width
        val height = intent?.getIntExtra(EXTRA_DASH_HEIGHT, DashResolution.DEFAULT.height)
            ?: DashResolution.DEFAULT.height
        return DashResolution.values().firstOrNull { it.width == width && it.height == height }
            ?: DashResolution.DEFAULT
    }

    private fun killHelper() {
        runCatching { PillionAdb.getInstance(this).runShell("pkill -f app.pillion.server.DashServer") }
    }

    private fun fail(message: String) {
        if (stopping) return
        _state.value = MirrorState.Error(message)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // If the user swipes OpenDash-AA away from Recents while AA settings automation is running,
        // cancel it immediately so it never keeps hijacking the screen in the background.
        AaServerAccessibilityService.cancelPendingTask()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        AaServerAccessibilityService.onDeveloperModeMissing = null
        AaServerAccessibilityService.cancelPendingTask()
        if (!ownsSession) {
            scope.cancel()
            super.onDestroy()
            return
        }
        stopping = true
        handlebarTapDetector.cancel()
        aaDockFocusController.reset()
        val localAa = aaSource
        val shouldAutoStopAa = aaDirectEnabled && autoStopAaOnExit && aaModeUsedInSession &&
            (localAa?.sawAaServerListeningInSession == true)
        val appCtx = applicationContext

        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        dashPromotedAtMs = 0L
        promotionGeneration++
        if (activeAaSource === aaSource) {
            activeAaSource = null
        }
        if (activeEngine === engine) {
            activeEngine = null
        }
        engine?.stop()
        engine = null
        DashHelper.stopWatchdog()
        scope.cancel()
        releaseWakeLock()
        _previewBitmap.value = null
        _resolvedViewport.value = null
        _aaStatusText.value = null
        _state.value = MirrorState.Idle
        _mode.value = CastMode.NONE
        notifyReturnHome()

        val source = dashSource
        aaSource = null
        Thread({
            try {
                runCatching { localAa?.stop() }
                runCatching { source?.quit() }
                runBlocking { scope.coroutineContext[Job]?.join() }
                if (source != null) {
                    synchronized(DashHelper) {
                        killHelper()
                        if (!DashHelper.waitUntilStopped()) {
                            Log.w(TAG, "dash: helper exit timeout; releasing session lock")
                        }
                    }
                }
                if (shouldAutoStopAa) {
                    Log.i(TAG, "Session stopped; requesting Accessibility auto-stop of AA Head Unit Server (zero port probe)")
                    AaServerAccessibilityService.requestToggleServer(
                        context = appCtx,
                        action = AaServerAccessibilityService.TargetAction.STOP_SERVER,
                        returnToPillion = true,
                    )
                }
            } finally {
                _state.value = MirrorState.Idle
                _mode.value = CastMode.NONE
            }
        }, "pillion-session-cleanup").start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pillion:mirror").apply {
            setReferenceCounted(false)
            acquire(MAX_SESSION_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun startForegroundTyped(type: Int) {
        val notification = buildNotification("Connecting to dash…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "OpenDash-AA", NotificationManager.IMPORTANCE_LOW),
            )
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("OpenDash-AA — Direct Dash Projection")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("OpenDash-AA — Direct Dash Projection")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    companion object {
        private const val PROMOTE_GRACE_MS = 2500L
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "pillion"
        private const val TAG = "Pillion"
        private const val MAX_SESSION_MS = 6L * 60 * 60 * 1000 // 6h riding cap
        private const val NAVILITE_SVC_HANDLEBAR_PLUS = 51
        private const val NAVILITE_SVC_HANDLEBAR_MINUS = 52
        private const val MAX_DASH_COMMAND_LOGS = 40
        private val dashLogLock = Any()

        const val ACTION_STOP = "app.pillion.action.STOP"
        const val ACTION_UPDATE_LIVE = "app.pillion.action.UPDATE_LIVE"
        const val ACTION_RETURN_HOME = "app.pillion.action.RETURN_HOME"

        const val EXTRA_AA_DIRECT = "aaDirect"
        const val EXTRA_BIKE_MODEL_ID = "bikeModelId"
        const val EXTRA_CONTENT_MODE = "contentMode"
        const val EXTRA_SAFE_LEFT_PX = "safeLeftPx"
        const val EXTRA_SAFE_TOP_PX = "safeTopPx"
        const val EXTRA_SAFE_BOTTOM_PX = "safeBottomPx"
        const val EXTRA_SAFE_RIGHT_PX = "safeRightPx"
        const val EXTRA_AA_DPI = "aaDpi"
        const val EXTRA_STATIC_JPEG_Q = "staticJpegQuality"
        const val EXTRA_DYNAMIC_JPEG_Q = "dynamicJpegQuality"
        const val EXTRA_AUTO_START_AA = "autoStartAa"
        const val EXTRA_AUTO_STOP_AA = "autoStopAa"
        const val EXTRA_HANDLEBAR_CONTROL_MODE = "handlebarControlMode"
        const val EXTRA_HANDLEBAR_MEDIA_ENABLED = "handlebarMediaEnabled"
        const val EXTRA_SWAP_HANDLEBAR_MEDIA = "swapHandlebarMedia"

        const val EXTRA_QUALITY = "quality"
        const val EXTRA_MAX_FPS = "maxFps"
        const val EXTRA_DASH_ENABLED = "dashEnabled"
        const val EXTRA_DASH_COMPONENT = "dashComponent"
        const val EXTRA_DASH_DPI = "dashDpi"
        const val EXTRA_MARGIN_LEFT = "marginLeft"
        const val EXTRA_MARGIN_BOTTOM = "marginBottom"
        const val EXTRA_MARGIN_COLOR = "marginColor"
        const val EXTRA_DASH_WIDTH = "dashWidth"
        const val EXTRA_DASH_HEIGHT = "dashHeight"
        const val EXTRA_SIM_ENABLED = "simEnabled"
        const val EXTRA_SIM_HOST = "simHost"
        const val EXTRA_SIM_PORT = "simPort"

        @Volatile var resultCode: Int = 0
        @Volatile var resultData: Intent? = null
        @Volatile private var activeAaSource: AaDashScreenSource? = null
        @Volatile private var activeEngine: MirrorEngine? = null

        private val _state = MutableStateFlow<MirrorState>(MirrorState.Idle)
        val state: StateFlow<MirrorState> = _state.asStateFlow()

        private val _mode = MutableStateFlow(CastMode.NONE)
        val mode: StateFlow<CastMode> = _mode.asStateFlow()

        private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
        val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

        private val _resolvedViewport = MutableStateFlow<String?>(null)
        val resolvedViewport: StateFlow<String?> = _resolvedViewport.asStateFlow()

        private val _aaStatusText = MutableStateFlow<String?>(null)
        val aaStatusText: StateFlow<String?> = _aaStatusText.asStateFlow()

        private val _dashCommandLogs = MutableStateFlow<List<DashCommandLogEntry>>(emptyList())
        val dashCommandLogs: StateFlow<List<DashCommandLogEntry>> = _dashCommandLogs.asStateFlow()

        private val _homeResetVersion = MutableStateFlow(0L)
        val homeResetVersion: StateFlow<Long> = _homeResetVersion.asStateFlow()

        fun notifyReturnHome() {
            _homeResetVersion.value = SystemClock.elapsedRealtime()
        }

        fun bringMainActivityToHome(context: Context) {
            runCatching {
                val homeIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_RETURN_HOME
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                }
                context.startActivity(homeIntent)
            }
        }

        fun clearDashCommandLogs() {
            synchronized(dashLogLock) {
                _dashCommandLogs.value = emptyList()
            }
        }

        /**
         * Simulator-only test trigger: sends `SVC_SIM_IGNITION_OFF (254)` over the active socket so
         * `receiver.py` actively closes the TCP connection from the receiver side (EOF), testing the
         * passive-disconnect teardown & auto-return-home lifecycle WITHOUT calling sender Stop directly.
         */
        fun triggerSimulatorIgnitionOffTest(): Boolean =
            activeEngine?.requestSimulatorPeerDisconnect() == true

        fun forwardPreviewTouch(actionMasked: Int, viewNormX: Float, viewNormY: Float) {
            activeAaSource?.forwardPreviewTouch(actionMasked, viewNormX, viewNormY)
        }

        fun forwardMultiTouch(
            croppedActiveOnly: Boolean,
            actionMasked: Int,
            actionIndex: Int,
            pointers: List<Triple<Int, Float, Float>>,
        ) {
            val src = activeAaSource ?: return
            if (croppedActiveOnly) {
                src.forwardActiveAaMultiTouch(actionMasked, actionIndex, pointers)
            } else {
                src.forwardFullFrameMultiTouch(actionMasked, actionIndex, pointers)
            }
        }

        fun forwardAaKey(keycode: Int) {
            activeAaSource?.handleAaKeyClick(keycode)
        }
    }
}
