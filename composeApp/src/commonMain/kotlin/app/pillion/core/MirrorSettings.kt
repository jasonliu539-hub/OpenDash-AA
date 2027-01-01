package app.pillion.core

import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.JpegEncodingPolicy
import app.pillion.core.display.MotorcycleFleetRegistry

/**
 * User-tunable session settings for both the all-in-one embedded Android Auto pipeline and legacy paths.
 */
data class MirrorSettings(
    val quality: Int = 40,
    val maxFps: Int = 15,
    val dashResolution: DashResolution = DashResolution.DEFAULT,
    val dashDpi: Int = DashDpi.DEFAULT,
    val dashMargins: DashMargins = DashMargins(),
    val dashMarginColor: DashMarginColor = DashMarginColor.Black,
    val simulatorEnabled: Boolean = false,
    val simulatorHost: String = DEFAULT_SIMULATOR_HOST,
    val simulatorPort: Int = DEFAULT_SIMULATOR_PORT,
    val bikeModelId: String = MotorcycleFleetRegistry.YAMAHA_AUTO_NAVILITE.id,
    val contentMode: DashContentMode = DashContentMode.ANDROID_AUTO,
    val safeArea: DisplaySafeArea = DisplaySafeArea(),
    val aaDpi: Int = DEFAULT_AA_DPI,
    val staticJpegQuality: Int = JpegEncodingPolicy.DEFAULT_STATIC_HIGH_QUALITY,
    val dynamicJpegQuality: Int = JpegEncodingPolicy.DEFAULT_FAST_MOTION_QUALITY,
    val autoStartAaServer: Boolean = true,
    val autoStopAaServer: Boolean = true,
    val showDashSimOverlay: Boolean = true,
    val handlebarControlMode: HandlebarControlMode = HandlebarControlMode.AA_CURSOR,
    val handlebarMediaEnabled: Boolean = true,
    val swapHandlebarMedia: Boolean = false,
) {
    fun toJpegPolicy(): JpegEncodingPolicy {
        val hi = staticJpegQuality.coerceIn(60, 96)
        val lo = dynamicJpegQuality.coerceIn(25, hi)
        val mid = ((hi + lo) / 2).coerceIn(lo, hi)
        val micro = ((hi * 3 + lo) / 4).coerceIn(mid, hi)
        return JpegEncodingPolicy(
            staticHighQuality = hi,
            microMotionQuality = micro,
            mediumMotionQuality = mid,
            fastMotionQuality = lo,
        )
    }

    companion object {
        const val DEFAULT_SIMULATOR_HOST = "127.0.0.1"
        const val DEFAULT_SIMULATOR_PORT = 28220
        const val DEFAULT_AA_DPI = 256
        const val MIN_AA_DPI = 160
        const val MAX_AA_DPI = 320
    }
}
