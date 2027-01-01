package app.pillion.android.aa

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import app.pillion.core.ScreenSource
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DashViewportSpec
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.JpegEncodingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Native 1:1 Pixel-Perfect [ScreenSource] driving motorcycle TFT dashboards with:
 * - [DashContentMode.ANDROID_AUTO]: Embedded `LocalAaClient` (`127.0.0.1:5277`) -> hardware H.264 ->
 *   `OffscreenGlSurfaceRenderer` (`EGL14 PbufferSurface` at native `480×234` or `480×240`) ->
 *   `AdaptiveJpegEncoder` (byte-budgeted static/dynamic JPEG).
 * - [DashContentMode.CALIBRATION_GRID]: `CalibrationFrameRenderer` (`1px` red border + `4px` ticks +
 *   left `0..100px` cyan/yellow ruler + `1px/2px` B&W sharpness patterns + `12..20px` Traditional Chinese).
 *
 * Starts immediately so the rider sees live AA preview on the phone even before the motorcycle CCU
 * connects, and reconfigures natively with ZERO secondary scaling when [resizeOutput] resolves `480×234` vs `480×240`.
 */
internal class AaDashScreenSource(
    context: Context,
    initialViewport: DashViewportSpec = DashViewportSpec.YAMAHA_XMAX_480x234,
    initialSafeArea: DisplaySafeArea = DisplaySafeArea(),
    initialContentMode: DashContentMode = DashContentMode.ANDROID_AUTO,
    initialAaWidth: Int = 1280,
    initialAaHeight: Int = 720,
    initialAaDpi: Int = 256,
    initialJpegPolicy: JpegEncodingPolicy = JpegEncodingPolicy(),
    onAaServerNotListening: (() -> Unit)? = null,
    onAaServerWedged: (() -> Unit)? = null,
    onAaServerClosed: (() -> Unit)? = null,
    onRoadNameChanged: ((String) -> Unit)? = null,
) : ScreenSource {

    private val appContext = context.applicationContext
    private val sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile var viewportWidth: Int = initialViewport.width
        private set
    @Volatile var viewportHeight: Int = initialViewport.height
        private set
    @Volatile var safeArea: DisplaySafeArea = initialSafeArea
        private set
    @Volatile var contentMode: DashContentMode = initialContentMode
        private set
    @Volatile private var aaWidth: Int = initialAaWidth
    @Volatile private var aaHeight: Int = initialAaHeight
    @Volatile private var aaDpi: Int = initialAaDpi
    @Volatile private var started = false

    private val initialMargins = computeMargins(initialViewport.width, initialViewport.height, initialSafeArea)

    private val glRenderer = OffscreenGlSurfaceRenderer(
        initialViewportWidth = initialViewport.width,
        initialViewportHeight = initialViewport.height,
        initialSafeArea = initialSafeArea,
        initialSourceWidth = initialAaWidth,
        initialSourceHeight = initialAaHeight,
        initialMarginWidth = initialMargins.first,
        initialMarginHeight = initialMargins.second,
    )

    private val aaClient = LocalAaClient(
        context = appContext,
        initialAaWidth = initialAaWidth,
        initialAaHeight = initialAaHeight,
        initialAaDpi = initialAaDpi,
        initialMarginWidth = initialMargins.first,
        initialMarginHeight = initialMargins.second,
        onActiveMarginsChanged = { srcW, srcH, mw, mh ->
            glRenderer.reconfigure(
                newSourceWidth = srcW,
                newSourceHeight = srcH,
                newMarginWidth = mw,
                newMarginHeight = mh,
            )
        },
        onServerNotListening = onAaServerNotListening,
        onServerWedged = onAaServerWedged,
        onServerClosed = onAaServerClosed,
        onRoadNameChanged = onRoadNameChanged,
    )

    private val calibrationRenderer = CalibrationFrameRenderer()
    private val jpegEncoder = AdaptiveJpegEncoder(initialJpegPolicy)
    private var captureScratchBitmap: Bitmap? = null

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

    val aaState: StateFlow<LocalAaClient.State> = aaClient.state
    val aaStatusText: StateFlow<String> = aaClient.statusText
    val sawAaServerListeningInSession: Boolean
        get() = aaClient.sawServerListeningInSession

    init {
        sourceScope.launch {
            glRenderer.previewFlow.collect { bmp ->
                if (contentMode == DashContentMode.ANDROID_AUTO && bmp != null) {
                    _previewBitmap.value = bmp
                }
            }
        }
    }

    override fun start() {
        if (started) return
        started = true
        val surface = glRenderer.start()
        if (contentMode == DashContentMode.ANDROID_AUTO) {
            aaClient.start(sourceScope, surface)
        } else {
            refreshCalibrationPreview()
        }
        Log.i(TAG, "AaDashScreenSource started (mode=$contentMode, native=${viewportWidth}x${viewportHeight})")
    }

    override fun resizeOutput(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == viewportWidth && height == viewportHeight) return
        Log.i(TAG, "Native viewport resolved/switched: ${viewportWidth}x${viewportHeight} -> ${width}x${height} (zero rescaling)")
        viewportWidth = width
        viewportHeight = height
        val (mw, mh) = computeMargins(width, height, safeArea)
        glRenderer.reconfigure(
            newViewportWidth = width,
            newViewportHeight = height,
            newSafeArea = safeArea,
            newMarginWidth = mw,
            newMarginHeight = mh,
        )
        aaClient.updateGeometry(mw, mh, aaDpi)
        jpegEncoder.reset()
        if (contentMode == DashContentMode.CALIBRATION_GRID) {
            refreshCalibrationPreview()
        }
    }

    fun updateLiveSettings(
        newContentMode: DashContentMode = contentMode,
        newSafeArea: DisplaySafeArea = safeArea,
        newAaDpi: Int = aaDpi,
        newJpegPolicy: JpegEncodingPolicy = jpegEncoder.policy,
    ) {
        val modeChanged = newContentMode != contentMode
        val safeChanged = newSafeArea != safeArea
        val dpiChanged = newAaDpi != aaDpi

        contentMode = newContentMode
        safeArea = newSafeArea
        aaDpi = newAaDpi
        jpegEncoder.policy = newJpegPolicy

        if (safeChanged || dpiChanged) {
            val (mw, mh) = computeMargins(viewportWidth, viewportHeight, newSafeArea)
            glRenderer.reconfigure(
                newSafeArea = newSafeArea,
                newMarginWidth = mw,
                newMarginHeight = mh,
            )
            aaClient.updateGeometry(mw, mh, newAaDpi)
            jpegEncoder.reset()
        }

        if (modeChanged) {
            jpegEncoder.reset()
            if (started) {
                if (newContentMode == DashContentMode.ANDROID_AUTO) {
                    val surface = glRenderer.inputSurface ?: glRenderer.start()
                    aaClient.start(sourceScope, surface)
                } else {
                    refreshCalibrationPreview()
                }
            }
        } else if (newContentMode == DashContentMode.CALIBRATION_GRID) {
            jpegEncoder.reset()
            refreshCalibrationPreview()
        }
    }

    /** Forward single-finger touch normalized `[0..1]` across the full `480×234` / `480×240` frame. */
    fun forwardPreviewTouch(actionMasked: Int, viewNormX: Float, viewNormY: Float) {
        forwardFullFrameMultiTouch(
            actionMasked = actionMasked,
            actionIndex = 0,
            pointers = listOf(Triple(0, viewNormX, viewNormY)),
        )
    }

    /** Forward single- or multi-touch normalized `[0..1]` across the full native dashboard frame. */
    fun forwardFullFrameMultiTouch(
        actionMasked: Int,
        actionIndex: Int,
        pointers: List<Triple<Int, Float, Float>>,
    ) {
        if (contentMode != DashContentMode.ANDROID_AUTO || pointers.isEmpty()) return
        val usable = safeArea.usableContentRect(viewportWidth, viewportHeight)
        val mapped = pointers.map { (id, vx, vy) ->
            val px = vx * viewportWidth
            val py = vy * viewportHeight
            val safeNormX = ((px - usable.left) / usable.width.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            val safeNormY = ((py - usable.top) / usable.height.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            Triple(id, safeNormX, safeNormY)
        }
        aaClient.sendSafeAreaTouch(actionMasked, actionIndex, mapped)
    }

    /** Forward single- or multi-touch normalized `[0..1]` directly inside the cropped active AA region. */
    fun forwardActiveAaMultiTouch(
        actionMasked: Int,
        actionIndex: Int,
        pointers: List<Triple<Int, Float, Float>>,
    ) {
        if (contentMode != DashContentMode.ANDROID_AUTO || pointers.isEmpty()) return
        aaClient.sendSafeAreaTouch(actionMasked, actionIndex, pointers)
    }

    fun handleAaKeyClick(keycode: Int) {
        if (contentMode == DashContentMode.ANDROID_AUTO) {
            aaClient.sendKeyClick(keycode)
        }
    }

    fun handleAaRotaryDelta(delta: Int) {
        if (contentMode == DashContentMode.ANDROID_AUTO) {
            aaClient.sendRotaryDelta(delta)
        }
    }

    override fun latestFrame(): ByteArray? {
        val w = viewportWidth
        val h = viewportHeight
        return when (contentMode) {
            DashContentMode.CALIBRATION_GRID -> {
                val bmp = calibrationRenderer.render(
                    width = w,
                    height = h,
                    safeArea = safeArea,
                    jpegQualityHint = jpegEncoder.policy.staticHighQuality,
                )
                if (_previewBitmap.value !== bmp) {
                    _previewBitmap.value = bmp
                }
                jpegEncoder.encode(bmp, expectedWidth = w, expectedHeight = h)
            }
            DashContentMode.ANDROID_AUTO -> {
                val frameBmp = glRenderer.copyLatestFrame(
                    reusableOut = captureScratchBitmap,
                    expectedWidth = w,
                    expectedHeight = h,
                ) ?: return null
                captureScratchBitmap = frameBmp
                jpegEncoder.encode(frameBmp, expectedWidth = w, expectedHeight = h)
            }
        }
    }

    override fun stop() {
        started = false
        aaClient.stop()
        glRenderer.release()
        sourceScope.cancel()
        _previewBitmap.value = null
    }

    private fun refreshCalibrationPreview() {
        val bmp = calibrationRenderer.render(
            width = viewportWidth,
            height = viewportHeight,
            safeArea = safeArea,
            jpegQualityHint = jpegEncoder.policy.staticHighQuality,
        )
        _previewBitmap.value = bmp
    }

    private fun computeMargins(vpW: Int, vpH: Int, sa: DisplaySafeArea): Pair<Int, Int> {
        val usable = sa.usableContentRect(vpW, vpH)
        return LocalAaClient.computeAspectMatchedMargins(
            aaW = aaWidth,
            aaH = aaHeight,
            usableW = usable.width,
            usableH = usable.height,
        )
    }

    companion object {
        private const val TAG = "PillionAA-Source"
    }
}
