package app.pillion

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import app.pillion.android.AdbPairingCoordinator
import app.pillion.android.AndroidDashAppCatalog
import app.pillion.android.AndroidDashSetup
import app.pillion.android.AndroidMirrorController
import app.pillion.android.AndroidSettingsStore
import app.pillion.android.AndroidWifiLink
import app.pillion.android.CaptureService
import app.pillion.android.DiagnosticLogs
import app.pillion.android.GitHubUpdateChecker
import app.pillion.android.SdlMirrorController
import app.pillion.android.aa.AaServerAccessibilityService
import app.pillion.android.sdl.SdlService
import app.pillion.core.AppInfo
import app.pillion.core.CastMode
import app.pillion.core.MirrorController
import app.pillion.core.MirrorSettings
import app.pillion.core.headunit.HeadUnitProfile
import app.pillion.core.headunit.registerBuiltInHeadUnits
import app.pillion.ui.App
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.Locale

/**
 * Owns Android runtime permissions (Bluetooth + Notifications only — NO MediaProjection consent dialog!)
 * and starts/updates the foreground [CaptureService] for the all-in-one Android Auto & 1:1 Calibration pipeline.
 */
class MainActivity : ComponentActivity() {

    private var pendingSettings = MirrorSettings()
    private val settingsStore by lazy { AndroidSettingsStore(applicationContext) }
    private val wifiLink by lazy { AndroidWifiLink(applicationContext, ::requestWifiPermissions) }
    private val accessibilityEnabledFlow = MutableStateFlow(false)

    private val previewImageFlow: StateFlow<ImageBitmap?> by lazy {
        CaptureService.previewBitmap
            .map { bmp -> bmp?.takeIf { !it.isRecycled }?.asImageBitmap() }
            .stateIn(lifecycleScope, SharingStarted.WhileSubscribed(5000), null)
    }

    private val aaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            launchAaDirectService(pendingSettings)
        }
    }

    private val wifiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) AdbPairingCoordinator.start(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerBuiltInHeadUnits()
        refreshAccessibilityStatus()

        val updateChecker = if (installedFromPlay()) null else GitHubUpdateChecker(AppInfo.REPO)
        val dashSetup = AndroidDashSetup(
            context = applicationContext,
            requestNotificationPermission = ::requestNotificationPermission,
        )
        val systemIsZh = Locale.getDefault().language.startsWith("zh", ignoreCase = true)

        setContent {
            App(
                controllerFor = ::controllerFor,
                updateChecker = updateChecker,
                settingsStore = settingsStore,
                dashSetup = dashSetup,
                dashAppCatalog = AndroidDashAppCatalog(applicationContext),
                onStartDash = ::startAaOrCalibration,
                onStopDash = ::stopMirroring,
                castMode = CaptureService.mode,
                onShareLogs = { DiagnosticLogs.share(this) },
                wifiLink = wifiLink,
                systemIsChinese = systemIsZh,
                isDevBuild = BuildConfig.IS_DEV_BUILD,
                previewImageFlow = previewImageFlow,
                resolvedViewportFlow = CaptureService.resolvedViewport,
                aaStatusTextFlow = CaptureService.aaStatusText,
                accessibilityEnabledFlow = accessibilityEnabledFlow,
                homeResetVersionFlow = CaptureService.homeResetVersion,
                dashCommandLogsFlow = CaptureService.dashCommandLogs,
                onClearDashCommandLogs = { CaptureService.clearDashCommandLogs() },
                onTriggerSimIgnitionOff = { CaptureService.triggerSimulatorIgnitionOffTest() },
                onPreviewTouch = { actionCode, normX, normY ->
                    val motionAction = when (actionCode) {
                        0 -> MotionEvent.ACTION_DOWN
                        2 -> MotionEvent.ACTION_MOVE
                        else -> MotionEvent.ACTION_UP
                    }
                    CaptureService.forwardPreviewTouch(motionAction, normX, normY)
                },
                onMultiTouch = { croppedActiveOnly, actionCode, actionIndex, pointers ->
                    val motionAction = when (actionCode) {
                        0 -> MotionEvent.ACTION_DOWN
                        1 -> MotionEvent.ACTION_UP
                        2 -> MotionEvent.ACTION_MOVE
                        5 -> MotionEvent.ACTION_POINTER_DOWN
                        6 -> MotionEvent.ACTION_POINTER_UP
                        else -> MotionEvent.ACTION_UP
                    }
                    CaptureService.forwardMultiTouch(croppedActiveOnly, motionAction, actionIndex, pointers)
                },
                onAaKey = { keycode ->
                    CaptureService.forwardAaKey(keycode)
                },
                onSetFullscreenLandscape = ::applyFullscreenLandscapeMode,
                onLiveSettingsUpdate = ::pushLiveSettingsToService,
                onOpenAccessibilitySettings = {
                    AaServerAccessibilityService.openSystemAccessibilitySettings(this)
                },
                onOpenAppDetailsSettings = {
                    AaServerAccessibilityService.openOwnAppDetailsSettings(this)
                },
                onOpenAaDeveloperSettings = {
                    AaServerAccessibilityService.openAaDeveloperSettings(this)
                },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == CaptureService.ACTION_RETURN_HOME) {
            applyFullscreenLandscapeMode(false)
            CaptureService.notifyReturnHome()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAccessibilityStatus()
    }

    private fun refreshAccessibilityStatus() {
        accessibilityEnabledFlow.value = AaServerAccessibilityService.isEnabledInSettings(applicationContext)
    }

    private fun applyFullscreenLandscapeMode(fullscreen: Boolean) {
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @Suppress("DEPRECATION")
    private fun installedFromPlay(): Boolean = runCatching {
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            packageManager.getInstallSourceInfo(packageName).installingPackageName
        } else {
            packageManager.getInstallerPackageName(packageName)
        }
        installer == "com.android.vending"
    }.getOrDefault(false)

    private fun controllerFor(profile: HeadUnitProfile): MirrorController =
        if (profile.requiresUsb) {
            SdlMirrorController(
                onStart = { startSdlService() },
                onStop = ::stopSdl,
            )
        } else {
            AndroidMirrorController(
                onStart = ::startAaOrCalibration,
                onStop = ::stopMirroring,
            )
        }

    private fun startAaOrCalibration(settings: MirrorSettings) {
        if (CaptureService.mode.value != CastMode.NONE) return
        pendingSettings = settings
        val missing = requiredPermissions(skipBluetooth = settings.simulatorEnabled).filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            launchAaDirectService(settings)
        } else {
            aaPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun launchAaDirectService(settings: MirrorSettings) {
        val intent = buildAaServiceIntent(settings)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun pushLiveSettingsToService(settings: MirrorSettings) {
        if (CaptureService.mode.value == CastMode.NONE) return
        val intent = buildAaServiceIntent(settings).setAction(CaptureService.ACTION_UPDATE_LIVE)
        startService(intent)
    }

    private fun buildAaServiceIntent(settings: MirrorSettings): Intent =
        Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_AA_DIRECT, true)
            .putExtra(CaptureService.EXTRA_BIKE_MODEL_ID, settings.bikeModelId)
            .putExtra(CaptureService.EXTRA_CONTENT_MODE, settings.contentMode.name)
            .putExtra(CaptureService.EXTRA_SAFE_LEFT_PX, settings.safeArea.effectiveLeftSafePx)
            .putExtra(CaptureService.EXTRA_SAFE_TOP_PX, settings.safeArea.topInset)
            .putExtra(CaptureService.EXTRA_SAFE_BOTTOM_PX, settings.safeArea.bottomInset)
            .putExtra(CaptureService.EXTRA_SAFE_RIGHT_PX, settings.safeArea.rightInset)
            .putExtra(CaptureService.EXTRA_AA_DPI, settings.aaDpi)
            .putExtra(CaptureService.EXTRA_STATIC_JPEG_Q, settings.staticJpegQuality)
            .putExtra(CaptureService.EXTRA_DYNAMIC_JPEG_Q, settings.dynamicJpegQuality)
            .putExtra(CaptureService.EXTRA_MAX_FPS, settings.maxFps)
            .putExtra(CaptureService.EXTRA_AUTO_START_AA, settings.autoStartAaServer)
            .putExtra(CaptureService.EXTRA_AUTO_STOP_AA, settings.autoStopAaServer)
            .putExtra(CaptureService.EXTRA_HANDLEBAR_CONTROL_MODE, settings.handlebarControlMode.name)
            .putExtra(CaptureService.EXTRA_HANDLEBAR_MEDIA_ENABLED, settings.handlebarMediaEnabled)
            .putExtra(CaptureService.EXTRA_SWAP_HANDLEBAR_MEDIA, settings.swapHandlebarMedia)
            .putExtra(CaptureService.EXTRA_SIM_ENABLED, settings.simulatorEnabled)
            .putExtra(CaptureService.EXTRA_SIM_HOST, settings.simulatorHost)
            .putExtra(CaptureService.EXTRA_SIM_PORT, settings.simulatorPort)

    private fun stopMirroring() {
        applyFullscreenLandscapeMode(false)
        CaptureService.notifyReturnHome()
        startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
    }

    private fun startSdlService() {
        val intent = Intent(this, SdlService::class.java)
            .putExtra(SdlService.EXTRA_APP_ID, SdlService.APP_ID_GARMIN)
            .putExtra(SdlService.EXTRA_MIRROR, true)
        val wifi = wifiLink.target()
        if (wifi != null) {
            getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(wifi.network)
            intent.putExtra(SdlService.EXTRA_TCP_HOST, wifi.host).putExtra(SdlService.EXTRA_TCP_PORT, wifi.port)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun stopSdl() {
        startService(Intent(this, SdlService::class.java).setAction(SdlService.ACTION_STOP))
        getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(null)
    }

    private fun requestWifiPermissions() {
        val wanted = buildList {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) runOnUiThread { wifiPermissionLauncher.launch(wanted.toTypedArray()) }
    }

    private fun requiredPermissions(skipBluetooth: Boolean = false): List<String> = buildList {
        if (!skipBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
