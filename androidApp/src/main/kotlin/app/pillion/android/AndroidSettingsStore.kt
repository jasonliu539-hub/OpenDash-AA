package app.pillion.android

import android.content.Context
import app.pillion.core.DashDpi
import app.pillion.core.DashMargins
import app.pillion.core.DashMarginColor
import app.pillion.core.DashResolution
import app.pillion.core.HandlebarControlMode
import app.pillion.core.MirrorSettings
import app.pillion.core.SettingsStore
import app.pillion.core.ThemeMode
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.IntPixelRect
import app.pillion.core.display.JpegEncodingPolicy
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.i18n.AppLanguage

/** [SettingsStore] backed by SharedPreferences. Single responsibility: persist preferences. */
class AndroidSettingsStore(context: Context) : SettingsStore {
    private val prefs = context.getSharedPreferences("pillion.settings", Context.MODE_PRIVATE)

    override fun themeMode(): ThemeMode =
        runCatching { ThemeMode.valueOf(prefs.getString(KEY_THEME, null) ?: ThemeMode.SYSTEM.name) }
            .getOrDefault(ThemeMode.SYSTEM)

    override fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME, mode.name).apply()
    }

    override fun dashEnabled(): Boolean = prefs.getBoolean(KEY_DASH_ENABLED, false)

    override fun setDashEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DASH_ENABLED, enabled).apply()
    }

    override fun dashResolution(): DashResolution =
        DashResolution.fromName(prefs.getString(KEY_DASH_RESOLUTION, null))

    override fun setDashResolution(resolution: DashResolution) {
        prefs.edit().putString(KEY_DASH_RESOLUTION, resolution.name).apply()
    }

    override fun dashDpi(): Int = DashDpi.snap(prefs.getInt(KEY_DASH_DPI, DashDpi.DEFAULT))
    override fun setDashDpi(dpi: Int) { prefs.edit().putInt(KEY_DASH_DPI, DashDpi.snap(dpi)).apply() }

    override fun dashMargins(): DashMargins {
        val defaults = DashMargins()
        return DashMargins.clamped(
            prefs.getInt("dash_left_margin", defaults.left),
            prefs.getInt("dash_bottom_margin", defaults.bottom),
        )
    }

    override fun setDashMargins(margins: DashMargins) {
        val safe = DashMargins.clamped(margins.left, margins.bottom)
        prefs.edit().putInt("dash_left_margin", safe.left).putInt("dash_bottom_margin", safe.bottom).apply()
    }

    override fun dashMarginColor() = DashMarginColor.fromName(prefs.getString("dash_margin_color", null))
    override fun setDashMarginColor(color: DashMarginColor) { prefs.edit().putString("dash_margin_color", color.name).apply() }

    override fun dashAppPackage(): String? = prefs.getString(KEY_DASH_APP, null)

    override fun setDashAppPackage(packageName: String?) {
        prefs.edit().putString(KEY_DASH_APP, packageName).apply()
    }

    override fun selectedBikeId(): String? = prefs.getString(KEY_BIKE, "yamaha-navilite")

    override fun setSelectedBikeId(id: String) {
        prefs.edit().putString(KEY_BIKE, id).apply()
    }

    override fun simulatorEnabled(): Boolean = prefs.getBoolean(KEY_SIM_ENABLED, false)

    override fun setSimulatorEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SIM_ENABLED, enabled).apply()
    }

    override fun simulatorHost(): String =
        prefs.getString(KEY_SIM_HOST, MirrorSettings.DEFAULT_SIMULATOR_HOST)
            ?.trim()
            ?.ifEmpty { MirrorSettings.DEFAULT_SIMULATOR_HOST }
            ?: MirrorSettings.DEFAULT_SIMULATOR_HOST

    override fun setSimulatorHost(host: String) {
        prefs.edit().putString(KEY_SIM_HOST, host.trim().ifEmpty { MirrorSettings.DEFAULT_SIMULATOR_HOST }).apply()
    }

    override fun simulatorPort(): Int =
        prefs.getInt(KEY_SIM_PORT, MirrorSettings.DEFAULT_SIMULATOR_PORT).coerceIn(1, 65535)

    override fun setSimulatorPort(port: Int) {
        prefs.edit().putInt(KEY_SIM_PORT, port.coerceIn(1, 65535)).apply()
    }

    override fun appLanguage(): AppLanguage =
        AppLanguage.fromCode(prefs.getString(KEY_APP_LANGUAGE, AppLanguage.SYSTEM.code))

    override fun setAppLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_APP_LANGUAGE, language.code).apply()
    }

    override fun bikeModelId(): String =
        MotorcycleFleetRegistry.byIdOrDefault(prefs.getString(KEY_BIKE_MODEL_ID, null)).id

    override fun setBikeModelId(modelId: String) {
        prefs.edit().putString(KEY_BIKE_MODEL_ID, MotorcycleFleetRegistry.byIdOrDefault(modelId).id).apply()
    }

    override fun contentMode(): DashContentMode =
        runCatching {
            DashContentMode.valueOf(prefs.getString(KEY_CONTENT_MODE, null) ?: DashContentMode.ANDROID_AUTO.name)
        }.getOrDefault(DashContentMode.ANDROID_AUTO)

    override fun setContentMode(mode: DashContentMode) {
        prefs.edit().putString(KEY_CONTENT_MODE, mode.name).apply()
    }

    override fun safeArea(): DisplaySafeArea {
        val rawLeft = prefs.getInt(KEY_SAFE_LEFT_PX, DisplaySafeArea.DEFAULT_LEFT_SAFE_PX)
        val leftSafe = DisplaySafeArea.snapLeftSafePx(rawLeft)
        return DisplaySafeArea.NONE.withLeftSafeWidth(leftSafe)
    }

    override fun setSafeArea(safeArea: DisplaySafeArea) {
        val snappedLeft = DisplaySafeArea.snapLeftSafePx(safeArea.effectiveLeftSafePx)
        prefs.edit()
            .putInt(KEY_SAFE_LEFT_PX, snappedLeft)
            .putInt(KEY_SAFE_TOP_PX, 0)
            .putInt(KEY_SAFE_BOTTOM_PX, 0)
            .putInt(KEY_SAFE_RIGHT_PX, 0)
            .apply()
    }

    override fun aaDpi(): Int =
        prefs.getInt(KEY_AA_DPI, MirrorSettings.DEFAULT_AA_DPI)
            .coerceIn(MirrorSettings.MIN_AA_DPI, MirrorSettings.MAX_AA_DPI)

    override fun setAaDpi(dpi: Int) {
        prefs.edit()
            .putInt(KEY_AA_DPI, dpi.coerceIn(MirrorSettings.MIN_AA_DPI, MirrorSettings.MAX_AA_DPI))
            .apply()
    }

    override fun staticJpegQuality(): Int =
        prefs.getInt(KEY_STATIC_JPEG_Q, JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY).coerceIn(60, 96)

    override fun setStaticJpegQuality(quality: Int) {
        prefs.edit().putInt(KEY_STATIC_JPEG_Q, quality.coerceIn(60, 96)).apply()
    }

    override fun dynamicJpegQuality(): Int =
        prefs.getInt(KEY_DYNAMIC_JPEG_Q, JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY).coerceIn(25, 85)

    override fun setDynamicJpegQuality(quality: Int) {
        prefs.edit().putInt(KEY_DYNAMIC_JPEG_Q, quality.coerceIn(25, 85)).apply()
    }

    override fun maxFps(): Int =
        prefs.getInt(KEY_MAX_FPS, 15).coerceIn(5, 20)

    override fun setMaxFps(fps: Int) {
        prefs.edit().putInt(KEY_MAX_FPS, fps.coerceIn(5, 20)).apply()
    }

    override fun autoStartAaServer(): Boolean =
        prefs.getBoolean(KEY_AUTO_START_AA, true)

    override fun setAutoStartAaServer(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_AA, enabled).apply()
    }

    override fun autoStopAaServer(): Boolean =
        prefs.getBoolean(KEY_AUTO_STOP_AA, true)

    override fun setAutoStopAaServer(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_STOP_AA, enabled).apply()
    }

    override fun showDashSimOverlay(): Boolean =
        prefs.getBoolean(KEY_SHOW_DASH_SIM_OVERLAY, true)

    override fun setShowDashSimOverlay(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_DASH_SIM_OVERLAY, enabled).apply()
    }

    override fun handlebarControlMode(): HandlebarControlMode {
        val stored = prefs.getString(KEY_HANDLEBAR_CONTROL_MODE, null)
        if (stored != null) {
            return HandlebarControlMode.fromName(stored, HandlebarControlMode.AA_CURSOR)
        }
        return if (prefs.getBoolean(KEY_HANDLEBAR_MEDIA_ENABLED, true)) {
            HandlebarControlMode.AA_CURSOR
        } else {
            HandlebarControlMode.OFF
        }
    }

    override fun setHandlebarControlMode(mode: HandlebarControlMode) {
        prefs.edit()
            .putString(KEY_HANDLEBAR_CONTROL_MODE, mode.name)
            .putBoolean(KEY_HANDLEBAR_MEDIA_ENABLED, mode != HandlebarControlMode.OFF)
            .apply()
    }

    override fun handlebarMediaEnabled(): Boolean =
        prefs.getBoolean(KEY_HANDLEBAR_MEDIA_ENABLED, true)

    override fun setHandlebarMediaEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HANDLEBAR_MEDIA_ENABLED, enabled).apply()
    }

    override fun swapHandlebarMedia(): Boolean =
        prefs.getBoolean(KEY_SWAP_HANDLEBAR_MEDIA, false)

    override fun setSwapHandlebarMedia(swapped: Boolean) {
        prefs.edit().putBoolean(KEY_SWAP_HANDLEBAR_MEDIA, swapped).apply()
    }

    private companion object {
        const val KEY_THEME = "theme_mode"
        const val KEY_DASH_ENABLED = "dash_enabled"
        const val KEY_DASH_RESOLUTION = "dash_resolution"
        const val KEY_BIKE = "selected_bike_id"
        const val KEY_DASH_APP = "dash_app_package"
        const val KEY_DASH_DPI = "dash_dpi"
        const val KEY_SIM_ENABLED = "sim_enabled"
        const val KEY_SIM_HOST = "sim_host"
        const val KEY_SIM_PORT = "sim_port"
        const val KEY_APP_LANGUAGE = "app_language"
        const val KEY_BIKE_MODEL_ID = "bike_model_id"
        const val KEY_CONTENT_MODE = "dash_content_mode"
        const val KEY_SAFE_LEFT_PX = "safe_left_px"
        const val KEY_SAFE_TOP_PX = "safe_top_px"
        const val KEY_SAFE_BOTTOM_PX = "safe_bottom_px"
        const val KEY_SAFE_RIGHT_PX = "safe_right_px"
        const val KEY_AA_DPI = "aa_dpi"
        const val KEY_STATIC_JPEG_Q = "static_jpeg_quality"
        const val KEY_DYNAMIC_JPEG_Q = "dynamic_jpeg_quality"
        const val KEY_MAX_FPS = "max_fps"
        const val KEY_AUTO_START_AA = "auto_start_aa_server"
        const val KEY_AUTO_STOP_AA = "auto_stop_aa_server"
        const val KEY_SHOW_DASH_SIM_OVERLAY = "show_dash_sim_overlay"
        const val KEY_HANDLEBAR_CONTROL_MODE = "handlebar_control_mode"
        const val KEY_HANDLEBAR_MEDIA_ENABLED = "handlebar_media_enabled"
        const val KEY_SWAP_HANDLEBAR_MEDIA = "swap_handlebar_media"
    }
}
