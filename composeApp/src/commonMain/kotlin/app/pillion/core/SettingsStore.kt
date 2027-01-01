package app.pillion.core

import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.JpegEncodingPolicy
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.i18n.AppLanguage

/**
 * Persists user preferences across launches. The UI depends on this abstraction (DIP); platforms
 * provide it (Android: SharedPreferences). A null store simply means "use defaults" (e.g. previews).
 */
interface SettingsStore {
    fun themeMode(): ThemeMode
    fun setThemeMode(mode: ThemeMode)

    /** Whether the user has opted into "dedicated dash display" mode (completed onboarding). */
    fun dashEnabled(): Boolean
    fun setDashEnabled(enabled: Boolean)

    /** Virtual display resolution for the dedicated dash helper. */
    fun dashResolution(): DashResolution
    fun setDashResolution(resolution: DashResolution)

    fun dashDpi(): Int = DashDpi.DEFAULT
    fun setDashDpi(dpi: Int) {}
    fun dashMargins(): DashMargins = DashMargins()
    fun setDashMargins(margins: DashMargins) {}
    fun dashMarginColor(): DashMarginColor = DashMarginColor.Black
    fun setDashMarginColor(color: DashMarginColor) {}

    /** Package selected for dedicated VD. Null means no choice yet. */
    fun dashAppPackage(): String? = null
    fun setDashAppPackage(packageName: String?) {}

    /** Legacy head-unit profile ID ([app.pillion.core.headunit.HeadUnitProfile.id]). */
    fun selectedBikeId(): String?
    fun setSelectedBikeId(id: String)

    /** Desktop NaviLite CCU simulator (`receiver.py`) over TCP (USB `adb reverse` or Wi-Fi LAN). */
    fun simulatorEnabled(): Boolean = false
    fun setSimulatorEnabled(enabled: Boolean) {}
    fun simulatorHost(): String = MirrorSettings.DEFAULT_SIMULATOR_HOST
    fun setSimulatorHost(host: String) {}
    fun simulatorPort(): Int = MirrorSettings.DEFAULT_SIMULATOR_PORT
    fun setSimulatorPort(port: Int) {}

    // --- All-in-One Pillion AA 1:1 Native Pipeline Settings ---
    fun appLanguage(): AppLanguage = AppLanguage.SYSTEM
    fun setAppLanguage(language: AppLanguage) {}

    fun bikeModelId(): String = MotorcycleFleetRegistry.YAMAHA_AUTO_NAVILITE.id
    fun setBikeModelId(modelId: String) {}

    fun contentMode(): DashContentMode = DashContentMode.ANDROID_AUTO
    fun setContentMode(mode: DashContentMode) {}

    fun safeArea(): DisplaySafeArea = DisplaySafeArea()
    fun setSafeArea(safeArea: DisplaySafeArea) {}

    fun aaDpi(): Int = MirrorSettings.DEFAULT_AA_DPI
    fun setAaDpi(dpi: Int) {}

    fun staticJpegQuality(): Int = JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY
    fun setStaticJpegQuality(quality: Int) {}

    fun dynamicJpegQuality(): Int = JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY
    fun setDynamicJpegQuality(quality: Int) {}

    fun maxFps(): Int = 15
    fun setMaxFps(fps: Int) {}

    fun autoStartAaServer(): Boolean = true
    fun setAutoStartAaServer(enabled: Boolean) {}

    fun autoStopAaServer(): Boolean = true
    fun setAutoStopAaServer(enabled: Boolean) {}

    fun showDashSimOverlay(): Boolean = true
    fun setShowDashSimOverlay(enabled: Boolean) {}

    fun handlebarControlMode(): HandlebarControlMode = HandlebarControlMode.AA_CURSOR
    fun setHandlebarControlMode(mode: HandlebarControlMode) {}

    fun handlebarMediaEnabled(): Boolean = true
    fun setHandlebarMediaEnabled(enabled: Boolean) {}

    fun swapHandlebarMedia(): Boolean = false
    fun setSwapHandlebarMedia(swapped: Boolean) {}
}
