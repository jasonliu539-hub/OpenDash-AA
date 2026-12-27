package app.pillion.core.display

import kotlin.jvm.JvmInline

/**
 * Pixel-exact integer rectangle (`[left, right) × [top, bottom)`) in native dashboard coordinates
 * (`160 DPI`, where `1 dp == 1 px`).
 */
data class IntPixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
}

/**
 * Native OEM firmware overlay avoidance configuration (in physical dashboard pixels).
 *
 * - [topInset] / [bottomInset] / [leftInset] / [rightInset]: outer overscan or status-bar crop insets.
 * - [leftOverlayExclusionRect]: localized firmware overlay rect, such as Yamaha's forced left `+` / `-`
 *   zoom buttons on NaviLite TFT dashboards (`x: 0..54, y: 52..182` by default).
 */
data class DisplaySafeArea(
    val topInset: Int = DEFAULT_TOP_INSET,
    val bottomInset: Int = DEFAULT_BOTTOM_INSET,
    val leftInset: Int = DEFAULT_LEFT_INSET,
    val rightInset: Int = DEFAULT_RIGHT_INSET,
    val leftOverlayExclusionRect: IntPixelRect? = DEFAULT_YAMAHA_LEFT_ZOOM_RECT,
) {
    /**
     * Compute the unobstructed primary rectangle for Android Auto / HUD UI inside [viewportWidth]x[viewportHeight],
     * guaranteeing that neither the 4-edge insets nor [leftOverlayExclusionRect] cover any UI controls.
     */
    fun usableContentRect(viewportWidth: Int, viewportHeight: Int): IntPixelRect {
        val overlayRight = leftOverlayExclusionRect?.right?.coerceAtLeast(0) ?: 0
        val safeLeft = maxOf(leftInset.coerceAtLeast(0), overlayRight).coerceAtMost(viewportWidth - 64)
        val safeTop = topInset.coerceAtLeast(0).coerceAtMost(viewportHeight - 64)
        val safeRight = (viewportWidth - rightInset.coerceAtLeast(0)).coerceAtLeast(safeLeft + 64)
        val safeBottom = (viewportHeight - bottomInset.coerceAtLeast(0)).coerceAtLeast(safeTop + 64)
        return IntPixelRect(safeLeft, safeTop, safeRight, safeBottom)
    }

    /** Visual focal center (e.g. map vehicle chevron) shifted horizontally to center within the unobstructed area. */
    fun visualFocalCenterPx(viewportWidth: Int, viewportHeight: Int): Pair<Int, Int> {
        val rect = usableContentRect(viewportWidth, viewportHeight)
        return rect.centerX to rect.centerY
    }

    fun withLeftSafeWidth(px: Int): DisplaySafeArea {
        if (px <= 0) {
            return copy(leftInset = 0, topInset = 0, bottomInset = 0, rightInset = 0, leftOverlayExclusionRect = null)
        }
        val snapped = snapLeftSafePx(px)
        return copy(
            topInset = 0,
            bottomInset = 0,
            leftInset = 0,
            rightInset = 0,
            leftOverlayExclusionRect = IntPixelRect(0, DEFAULT_OVERLAY_TOP, snapped, DEFAULT_OVERLAY_BOTTOM),
        )
    }

    val effectiveLeftSafePx: Int
        get() = maxOf(leftInset, leftOverlayExclusionRect?.right ?: 0)

    companion object {
        const val DEFAULT_TOP_INSET = 0
        const val DEFAULT_BOTTOM_INSET = 0
        const val DEFAULT_LEFT_INSET = 0
        const val DEFAULT_RIGHT_INSET = 0
        const val MIN_LEFT_SAFE_PX = 36
        const val MAX_LEFT_SAFE_PX = 64
        const val LEFT_SAFE_STEP_PX = 2
        const val DEFAULT_LEFT_SAFE_PX = 54
        const val DEFAULT_OVERLAY_TOP = 52
        const val DEFAULT_OVERLAY_BOTTOM = 182
        const val MAX_INSET_PX = 100

        /** Yamaha XMAX 300 4.2" physical TFT panel geometry (`480×272` = `38 px` top OEM status bar + `480×234` NaviLite canvas). */
        const val XMAX_FULL_PANEL_WIDTH = 480
        const val XMAX_FULL_PANEL_HEIGHT = 272
        const val XMAX_TOP_STATUS_BAR_PX = 38
        const val XMAX_ACTIVE_CANVAS_HEIGHT = 234
        const val XMAX_OEM_BUTTON_VISUAL_RIGHT_PX = 45

        fun snapLeftSafePx(px: Int): Int {
            val clamped = px.coerceIn(MIN_LEFT_SAFE_PX, MAX_LEFT_SAFE_PX)
            val steps = (clamped - MIN_LEFT_SAFE_PX + LEFT_SAFE_STEP_PX / 2) / LEFT_SAFE_STEP_PX
            return (MIN_LEFT_SAFE_PX + steps * LEFT_SAFE_STEP_PX).coerceIn(MIN_LEFT_SAFE_PX, MAX_LEFT_SAFE_PX)
        }

        val NONE = DisplaySafeArea(0, 0, 0, 0, leftOverlayExclusionRect = null)

        val DEFAULT_YAMAHA_LEFT_ZOOM_RECT = IntPixelRect(
            left = 0,
            top = DEFAULT_OVERLAY_TOP,
            right = DEFAULT_LEFT_SAFE_PX,
            bottom = DEFAULT_OVERLAY_BOTTOM,
        )
    }
}

/**
 * Adaptive static/dynamic JPEG compression policy tuned for 131 PPI TFT dashboards over ~145 KB/s Bluetooth SPP.
 */
data class JpegEncodingPolicy(
    val staticHighQuality: Int = DEFAULT_STATIC_HIGH_QUALITY,
    val microMotionQuality: Int = DEFAULT_MICRO_MOTION_QUALITY,
    val mediumMotionQuality: Int = DEFAULT_MEDIUM_MOTION_QUALITY,
    val fastMotionQuality: Int = DEFAULT_FAST_MOTION_QUALITY,
    val maxStaticFrameBytes: Int = DEFAULT_MAX_STATIC_FRAME_BYTES,
    val maxDynamicFrameBytes: Int = DEFAULT_MAX_DYNAMIC_FRAME_BYTES,
    val microMotionThresholdPermille: Int = 25,   // <= 2.5% pixels changed (e.g. clock / speed digit)
    val fastMotionThresholdPermille: Int = 140,   // > 14.0% pixels changed (fast map panning / turns)
    val perChannelDiffTolerance: Int = 10,        // ignore minor H.264 quantization noise (< 10/255)
) {
    companion object {
        // Q=88 keeps full 1:1 Y-luma sharpness while staying just below Skia's Q>=90 4:4:4 size cliff!
        const val DEFAULT_STATIC_HIGH_QUALITY = 88
        const val DEFAULT_MICRO_MOTION_QUALITY = 82
        const val DEFAULT_MEDIUM_MOTION_QUALITY = 64
        const val DEFAULT_FAST_MOTION_QUALITY = 48
        // Byte budgets tuned for ~145 KB/s Bluetooth SPP so static/calibration & dynamic frames hold 11–15 FPS
        const val DEFAULT_MAX_STATIC_FRAME_BYTES = 12_500
        const val DEFAULT_MAX_DYNAMIC_FRAME_BYTES = 10_200
    }
}

/** Open vendor identifier so future motorcycle manufacturers can register without modifying an enum. */
@JvmInline
value class BikeVendor(val id: String) {
    companion object {
        val Yamaha = BikeVendor("yamaha")
        val Honda = BikeVendor("honda")
        val Bmw = BikeVendor("bmw")
        val Cfmoto = BikeVendor("cfmoto")
        val Custom = BikeVendor("custom")
    }
}

/** Open dashboard wire-protocol identifier so non-NaviLite transports plug in cleanly. */
@JvmInline
value class DashProtocolKind(val id: String) {
    companion object {
        val YamahaNaviLite = DashProtocolKind("yamaha-navilite")
        val YamahaSdl = DashProtocolKind("yamaha-sdl")
        val ExtensibleCustom = DashProtocolKind("custom-protocol")
    }
}

/** Exact native pixel dimensions of a motorcycle dashboard's projection viewport. */
data class DashViewportSpec(
    val width: Int,
    val height: Int,
    val physicalPpi: Int = 131,
    val densityDpi: Int = NATIVE_1_TO_1_DPI,
) {
    companion object {
        const val NATIVE_1_TO_1_DPI = 160
        val YAMAHA_XMAX_480x234 = DashViewportSpec(width = 480, height = 234, physicalPpi = 131)
        val YAMAHA_MT_480x240 = DashViewportSpec(width = 480, height = 240, physicalPpi = 131)
        val YAMAHA_SDL_640x360 = DashViewportSpec(width = 640, height = 360, physicalPpi = 155)
    }
}

/**
 * Defines how a motorcycle model resolves its native output viewport.
 *
 * Unlike the original Pillion mirror path (which captured at 480x240 and bilinearly squished to 480x234),
 * both [Fixed] and [AutoByHandshake] configure the off-screen renderer & AA margins directly at the
 * resolved native dimensions with ZERO secondary bitmap scaling.
 */
sealed class ViewportResolutionStrategy {
    data class Fixed(val viewport: DashViewportSpec) : ViewportResolutionStrategy()
    data class AutoByHandshake(
        val initialFallback: DashViewportSpec = DashViewportSpec.YAMAHA_XMAX_480x234,
    ) : ViewportResolutionStrategy()
}

data class MotorcycleModelSpec(
    val id: String,
    val vendor: BikeVendor,
    val protocol: DashProtocolKind,
    val nameZhTw: String,
    val nameEn: String,
    val subtitleZhTw: String,
    val subtitleEn: String,
    val viewportStrategy: ViewportResolutionStrategy,
    val defaultSafeArea: DisplaySafeArea,
    val defaultAaDpi: Int = 256,
)

/**
 * Extensible registry of supported motorcycle models across vendors and screen geometries.
 * Third-party or future vendor modules register new [MotorcycleModelSpec] entries at startup (OCP).
 */
object MotorcycleFleetRegistry {
    private val models = linkedMapOf<String, MotorcycleModelSpec>()

    val YAMAHA_AUTO_NAVILITE = MotorcycleModelSpec(
        id = "yamaha-navilite-auto",
        vendor = BikeVendor.Yamaha,
        protocol = DashProtocolKind.YamahaNaviLite,
        nameZhTw = "Yamaha 自動識別車型 (XMAX / MT / R 系列)",
        nameEn = "Yamaha Auto-Detect (XMAX / MT / R Series)",
        subtitleZhTw = "握手時依 CCU 料號直接切換 480×234 或 480×240 原生渲染（零二次縮放）",
        subtitleEn = "Switches natively between 480×234 & 480×240 via CCU part number (zero rescaling)",
        viewportStrategy = ViewportResolutionStrategy.AutoByHandshake(DashViewportSpec.YAMAHA_XMAX_480x234),
        defaultSafeArea = DisplaySafeArea(),
        defaultAaDpi = 256,
    )

    val YAMAHA_XMAX_300 = MotorcycleModelSpec(
        id = "yamaha-xmax-234",
        vendor = BikeVendor.Yamaha,
        protocol = DashProtocolKind.YamahaNaviLite,
        nameZhTw = "Yamaha XMAX 300 / Tech MAX / NMAX",
        nameEn = "Yamaha XMAX 300 / Tech MAX / NMAX",
        subtitleZhTw = "4.2\" TFT (CCU 006-B3952 · 原生鎖定 480×234 px)",
        subtitleEn = "4.2\" TFT (CCU 006-B3952 · Locked native 480×234 px)",
        viewportStrategy = ViewportResolutionStrategy.Fixed(DashViewportSpec.YAMAHA_XMAX_480x234),
        defaultSafeArea = DisplaySafeArea(),
        defaultAaDpi = 256,
    )

    val YAMAHA_MT_SERIES = MotorcycleModelSpec(
        id = "yamaha-mt-240",
        vendor = BikeVendor.Yamaha,
        protocol = DashProtocolKind.YamahaNaviLite,
        nameZhTw = "Yamaha MT-07 / MT-09 / R7 / R9 / XSR900",
        nameEn = "Yamaha MT-07 / MT-09 / R7 / R9 / XSR900",
        subtitleZhTw = "TFT 導航儀表 (CCU 006-B4160 / B4920 · 原生鎖定 480×240 px)",
        subtitleEn = "TFT Dash (CCU 006-B4160 / B4920 · Locked native 480×240 px)",
        viewportStrategy = ViewportResolutionStrategy.Fixed(DashViewportSpec.YAMAHA_MT_480x240),
        defaultSafeArea = DisplaySafeArea(),
        defaultAaDpi = 256,
    )

    init {
        register(YAMAHA_AUTO_NAVILITE)
        register(YAMAHA_XMAX_300)
        register(YAMAHA_MT_SERIES)
    }

    fun register(spec: MotorcycleModelSpec) {
        models[spec.id] = spec
    }

    fun all(): List<MotorcycleModelSpec> = models.values.toList()

    fun byIdOrDefault(id: String?): MotorcycleModelSpec =
        (id?.let { models[it] }) ?: YAMAHA_AUTO_NAVILITE

    /** Resolve exact native [DashViewportSpec] from a NaviLite CCU firmware part number. */
    fun resolveYamahaViewport(partNumber: String): DashViewportSpec = when {
        partNumber.startsWith("006-B3952") -> DashViewportSpec.YAMAHA_XMAX_480x234
        else -> DashViewportSpec.YAMAHA_MT_480x240
    }
}

/** Content source rendered natively onto the motorcycle's viewport. */
enum class DashContentMode {
    /** Embedded Android Auto client (`127.0.0.1:5277`) -> off-screen hardware H.264 -> adaptive JPEG. */
    ANDROID_AUTO,
    /** 1:1 Pixel-Perfect sharpness & OEM overlay coordinate ruler calibration test page. */
    CALIBRATION_GRID,
}

/** Diagnostic record of an inbound NaviLite command/button packet received from the motorcycle CCU or simulator. */
data class DashCommandLogEntry(
    val timestampText: String,
    val serviceId: Int,
    val payloadHex: String,
    val payloadSize: Int,
    val actionSummary: String,
)
