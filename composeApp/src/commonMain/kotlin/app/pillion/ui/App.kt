package app.pillion.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import app.pillion.core.CastMode
import app.pillion.core.DashAppCatalog
import app.pillion.core.DashSetup
import app.pillion.core.HandlebarControlMode
import app.pillion.core.MirrorController
import app.pillion.core.MirrorSettings
import app.pillion.core.SettingsStore
import app.pillion.core.ThemeMode
import app.pillion.core.UpdateChecker
import app.pillion.core.WifiLink
import app.pillion.core.display.DashCommandLogEntry
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.JpegEncodingPolicy
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.headunit.HeadUnitProfile
import app.pillion.core.headunit.HeadUnitRegistry
import app.pillion.core.i18n.AppLanguage
import app.pillion.core.i18n.LocalAppStrings
import app.pillion.core.i18n.stringsFor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The upstream GitHub repository reference. */
const val REPO_URL = "https://github.com/jasonliu539-hub/OpenDash-AA"

/**
 * Top-level Compose root for **Pillion AA** (all-in-one Android Auto + 1:1 native motorcycle dash projection).
 * Provides bilingual [LocalAppStrings] (`zh-TW` / `en`) and routes cleanly between [HomeScreen] and [SettingsScreen].
 */
@Composable
fun App(
    controllerFor: (HeadUnitProfile) -> MirrorController,
    updateChecker: UpdateChecker? = null,
    settingsStore: SettingsStore? = null,
    dashSetup: DashSetup? = null,
    dashAppCatalog: DashAppCatalog? = null,
    onStartDash: ((MirrorSettings) -> Unit)? = null,
    onStopDash: (() -> Unit)? = null,
    castMode: StateFlow<CastMode> = MutableStateFlow(CastMode.NONE),
    onShareLogs: (() -> Unit)? = null,
    wifiLink: WifiLink? = null,
    systemIsChinese: Boolean = true,
    isDevBuild: Boolean = false,
    previewImageFlow: StateFlow<ImageBitmap?> = MutableStateFlow(null),
    resolvedViewportFlow: StateFlow<String?> = MutableStateFlow(null),
    aaStatusTextFlow: StateFlow<String?> = MutableStateFlow(null),
    accessibilityEnabledFlow: StateFlow<Boolean> = MutableStateFlow(false),
    homeResetVersionFlow: StateFlow<Long> = MutableStateFlow(0L),
    dashCommandLogsFlow: StateFlow<List<DashCommandLogEntry>> = MutableStateFlow(emptyList()),
    onClearDashCommandLogs: (() -> Unit)? = null,
    onTriggerSimIgnitionOff: (() -> Boolean)? = null,
    onPreviewTouch: ((action: Int, normX: Float, normY: Float) -> Unit)? = null,
    onMultiTouch: ((croppedActiveOnly: Boolean, actionCode: Int, actionIndex: Int, pointers: List<Triple<Int, Float, Float>>) -> Unit)? = null,
    onAaKey: ((keycode: Int) -> Unit)? = null,
    onSetFullscreenLandscape: ((Boolean) -> Unit)? = null,
    onLiveSettingsUpdate: ((MirrorSettings) -> Unit)? = null,
    onOpenAccessibilitySettings: (() -> Unit)? = null,
    onOpenAaDeveloperSettings: (() -> Unit)? = null,
) {
    var themeMode by remember { mutableStateOf(settingsStore?.themeMode() ?: ThemeMode.SYSTEM) }
    var appLanguage by remember { mutableStateOf(settingsStore?.appLanguage() ?: AppLanguage.SYSTEM) }
    val strings = remember(appLanguage, systemIsChinese) { stringsFor(appLanguage, systemIsChinese) }

    CompositionLocalProvider(LocalAppStrings provides strings) {
        PillionTheme(themeMode) {
            val defaultHeadUnit = remember {
                val savedId = settingsStore?.selectedBikeId() ?: "yamaha-navilite"
                HeadUnitRegistry.byId(savedId) ?: HeadUnitRegistry.all().first()
            }
            val controller = remember(defaultHeadUnit.id) { controllerFor(defaultHeadUnit) }
            val state by controller.state.collectAsState()
            val activeMode by castMode.collectAsState()
            val previewImage by previewImageFlow.collectAsState()
            val resolvedViewport by resolvedViewportFlow.collectAsState()
            val aaStatusText by aaStatusTextFlow.collectAsState()
            val accessibilityEnabled by accessibilityEnabledFlow.collectAsState()
            val homeResetVersion by homeResetVersionFlow.collectAsState()
            val dashCommandLogs by dashCommandLogsFlow.collectAsState()

            var showSettings by rememberSaveable { mutableStateOf(false) }

            // Automatically navigate back to the clean Home screen whenever projection stops
            // (user Stop, AA Head Unit Server 5277 shutdown, or vehicle passive disconnect / ignition off)
            LaunchedEffect(homeResetVersion) {
                if (homeResetVersion > 0L) {
                    showSettings = false
                }
            }

            var bikeModelId by remember {
                mutableStateOf(settingsStore?.bikeModelId() ?: MotorcycleFleetRegistry.YAMAHA_AUTO_NAVILITE.id)
            }
            var contentMode by remember {
                mutableStateOf(settingsStore?.contentMode() ?: DashContentMode.ANDROID_AUTO)
            }
            var safeArea by remember {
                mutableStateOf(settingsStore?.safeArea() ?: DisplaySafeArea())
            }
            var aaDpi by remember {
                mutableStateOf(settingsStore?.aaDpi() ?: MirrorSettings.DEFAULT_AA_DPI)
            }
            var staticJpegQuality by remember {
                mutableStateOf(settingsStore?.staticJpegQuality() ?: JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY)
            }
            var dynamicJpegQuality by remember {
                mutableStateOf(settingsStore?.dynamicJpegQuality() ?: JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY)
            }
            var maxFps by remember {
                mutableStateOf(settingsStore?.maxFps() ?: 15)
            }
            var autoStartAaServer by remember {
                mutableStateOf(settingsStore?.autoStartAaServer() ?: true)
            }
            var autoStopAaServer by remember {
                mutableStateOf(settingsStore?.autoStopAaServer() ?: true)
            }
            var showDashSimOverlay by remember {
                mutableStateOf(settingsStore?.showDashSimOverlay() ?: true)
            }
            var handlebarControlMode by remember {
                mutableStateOf(settingsStore?.handlebarControlMode() ?: HandlebarControlMode.AA_CURSOR)
            }
            var swapHandlebarMedia by remember {
                mutableStateOf(settingsStore?.swapHandlebarMedia() ?: false)
            }
            var simulatorEnabled by remember {
                mutableStateOf(settingsStore?.simulatorEnabled() ?: false)
            }
            var simulatorHost by remember {
                mutableStateOf(settingsStore?.simulatorHost() ?: MirrorSettings.DEFAULT_SIMULATOR_HOST)
            }
            val simulatorPort = remember {
                settingsStore?.simulatorPort() ?: MirrorSettings.DEFAULT_SIMULATOR_PORT
            }

            fun buildSettings(
                overrideMode: DashContentMode = contentMode,
                overrideSafeArea: DisplaySafeArea = safeArea,
                overrideAaDpi: Int = aaDpi,
                overrideStaticQ: Int = staticJpegQuality,
                overrideDynamicQ: Int = dynamicJpegQuality,
                overrideAutoStart: Boolean = autoStartAaServer,
                overrideAutoStop: Boolean = autoStopAaServer,
                overrideShowSimOverlay: Boolean = showDashSimOverlay,
                overrideHandlebarMode: HandlebarControlMode = handlebarControlMode,
                overrideSwapHandlebarMedia: Boolean = swapHandlebarMedia,
            ): MirrorSettings = MirrorSettings(
                quality = overrideDynamicQ,
                maxFps = maxFps,
                simulatorEnabled = isDevBuild && simulatorEnabled,
                simulatorHost = simulatorHost,
                simulatorPort = simulatorPort,
                bikeModelId = bikeModelId,
                contentMode = if (isDevBuild) overrideMode else DashContentMode.ANDROID_AUTO,
                safeArea = overrideSafeArea,
                aaDpi = overrideAaDpi,
                staticJpegQuality = overrideStaticQ,
                dynamicJpegQuality = overrideDynamicQ,
                autoStartAaServer = overrideAutoStart,
                autoStopAaServer = overrideAutoStop,
                showDashSimOverlay = isDevBuild && overrideShowSimOverlay,
                handlebarControlMode = overrideHandlebarMode,
                handlebarMediaEnabled = overrideHandlebarMode != HandlebarControlMode.OFF,
                swapHandlebarMedia = overrideSwapHandlebarMedia,
            )

            BackHandler(enabled = showSettings) {
                showSettings = false
            }

            val effectiveContentMode = if (isDevBuild) contentMode else DashContentMode.ANDROID_AUTO
            val effectiveSimulatorEnabled = isDevBuild && simulatorEnabled
            val effectiveShowDashSimOverlay = isDevBuild && showDashSimOverlay

            val selectedBikeSpec = remember(bikeModelId) {
                MotorcycleFleetRegistry.byIdOrDefault(bikeModelId)
            }
            val bikeDisplayLabel = buildString {
                append(if (strings.isZh) selectedBikeSpec.nameZhTw else selectedBikeSpec.nameEn)
                if (effectiveSimulatorEnabled) {
                    append(" · Sim ($simulatorHost:$simulatorPort)")
                } else {
                    append(" · Bluetooth")
                }
            }

            if (showSettings) {
                SettingsScreen(
                    isDevBuild = isDevBuild,
                    appLanguage = appLanguage,
                    onAppLanguage = {
                        appLanguage = it
                        settingsStore?.setAppLanguage(it)
                    },
                    themeMode = themeMode,
                    onThemeMode = {
                        themeMode = it
                        settingsStore?.setThemeMode(it)
                    },
                    bikeModelId = bikeModelId,
                    onBikeModelId = {
                        bikeModelId = it
                        settingsStore?.setBikeModelId(it)
                    },
                    safeArea = safeArea,
                    onSafeArea = {
                        val normalized = it.withLeftSafeWidth(it.effectiveLeftSafePx)
                        safeArea = normalized
                        settingsStore?.setSafeArea(normalized)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideSafeArea = normalized))
                        }
                    },
                    handlebarControlMode = handlebarControlMode,
                    onHandlebarControlMode = {
                        handlebarControlMode = it
                        settingsStore?.setHandlebarControlMode(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideHandlebarMode = it))
                        }
                    },
                    swapHandlebarMedia = swapHandlebarMedia,
                    onSwapHandlebarMedia = {
                        swapHandlebarMedia = it
                        settingsStore?.setSwapHandlebarMedia(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideSwapHandlebarMedia = it))
                        }
                    },
                    aaDpi = aaDpi,
                    onAaDpi = {
                        aaDpi = it
                        settingsStore?.setAaDpi(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideAaDpi = it))
                        }
                    },
                    autoStartAaServer = autoStartAaServer,
                    onAutoStartAaServer = {
                        autoStartAaServer = it
                        settingsStore?.setAutoStartAaServer(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideAutoStart = it))
                        }
                    },
                    autoStopAaServer = autoStopAaServer,
                    onAutoStopAaServer = {
                        autoStopAaServer = it
                        settingsStore?.setAutoStopAaServer(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideAutoStop = it))
                        }
                    },
                    accessibilityEnabled = accessibilityEnabled,
                    onOpenAccessibilitySettings = { onOpenAccessibilitySettings?.invoke() },
                    onOpenAaDeveloperSettings = { onOpenAaDeveloperSettings?.invoke() },
                    staticJpegQuality = staticJpegQuality,
                    onStaticJpegQuality = {
                        staticJpegQuality = it
                        settingsStore?.setStaticJpegQuality(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideStaticQ = it))
                        }
                    },
                    dynamicJpegQuality = dynamicJpegQuality,
                    onDynamicJpegQuality = {
                        dynamicJpegQuality = it
                        settingsStore?.setDynamicJpegQuality(it)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideDynamicQ = it))
                        }
                    },
                    onQualityPreset = { staticQ, dynamicQ ->
                        staticJpegQuality = staticQ
                        dynamicJpegQuality = dynamicQ
                        settingsStore?.setStaticJpegQuality(staticQ)
                        settingsStore?.setDynamicJpegQuality(dynamicQ)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(
                                buildSettings(overrideStaticQ = staticQ, overrideDynamicQ = dynamicQ),
                            )
                        }
                    },
                    maxFps = maxFps,
                    onMaxFps = {
                        maxFps = it
                        settingsStore?.setMaxFps(it)
                    },
                    simulatorEnabled = simulatorEnabled,
                    simulatorHost = simulatorHost,
                    simulatorPort = simulatorPort,
                    isSessionActive = activeMode != CastMode.NONE,
                    onSimulatorEnabled = {
                        simulatorEnabled = it
                        settingsStore?.setSimulatorEnabled(it)
                    },
                    onSimulatorHost = {
                        simulatorHost = it
                        settingsStore?.setSimulatorHost(it)
                    },
                    onTriggerSimIgnitionOff = { onTriggerSimIgnitionOff?.invoke() == true },
                    dashCommandLogs = dashCommandLogs,
                    onClearDashCommandLogs = onClearDashCommandLogs,
                    onShareLogs = onShareLogs,
                    onBack = { showSettings = false },
                )
            } else {
                HomeScreen(
                    isDevBuild = isDevBuild,
                    state = state,
                    castMode = activeMode,
                    homeResetVersion = homeResetVersion,
                    bikeSummary = bikeDisplayLabel,
                    resolvedViewport = resolvedViewport,
                    aaStatusText = aaStatusText,
                    contentMode = effectiveContentMode,
                    onContentModeChange = { newMode ->
                        contentMode = newMode
                        settingsStore?.setContentMode(newMode)
                        if (activeMode != CastMode.NONE) {
                            onLiveSettingsUpdate?.invoke(buildSettings(overrideMode = newMode))
                        }
                    },
                    safeArea = safeArea,
                    onSafeAreaChange = if (isDevBuild) {
                        { updated ->
                            val normalized = updated.withLeftSafeWidth(updated.effectiveLeftSafePx)
                            safeArea = normalized
                            settingsStore?.setSafeArea(normalized)
                            if (activeMode != CastMode.NONE) {
                                onLiveSettingsUpdate?.invoke(buildSettings(overrideSafeArea = normalized))
                            }
                        }
                    } else {
                        null
                    },
                    showDashSimOverlay = effectiveShowDashSimOverlay,
                    onShowDashSimOverlayChange = if (isDevBuild) {
                        { enabled ->
                            showDashSimOverlay = enabled
                            settingsStore?.setShowDashSimOverlay(enabled)
                        }
                    } else {
                        null
                    },
                    simulatorEnabled = effectiveSimulatorEnabled,
                    onTriggerSimIgnitionOff = if (isDevBuild) onTriggerSimIgnitionOff else null,
                    previewImage = previewImage,
                    onPreviewTouch = onPreviewTouch,
                    onMultiTouch = onMultiTouch,
                    onAaKey = onAaKey,
                    onSetFullscreenLandscape = onSetFullscreenLandscape,
                    accessibilityEnabled = accessibilityEnabled,
                    autoStartAaServer = autoStartAaServer,
                    onOpenSettings = { showSettings = true },
                    onStart = { controller.start(buildSettings()) },
                    onStop = { controller.stop() },
                )
            }
        }
    }
}
