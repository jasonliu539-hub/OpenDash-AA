package app.pillion.android.aa

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import android.view.MotionEvent
import app.pillion.core.ScreenSource
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DashViewportSpec
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.JpegEncodingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private val dockHighlightSlotProvider: (() -> Int?)? = null,
    private val isInAppDrawerProvider: (() -> Boolean)? = null,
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
    private val dockHighlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(52, 56, 189, 248) // subtle cyan glow
    }
    private val dockHighlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.rgb(56, 189, 248) // crisp sky-cyan ring
    }
    private val drawerActiveBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.rgb(245, 158, 11) // amber border indicating App Drawer control mode
    }
    private val dockHighlightRect = RectF()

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

    /** Tap one of the 3 fixed right-hand Android Auto dock icons (0=top app, 1=middle app, 2=all apps). */
    fun tapRightDockSlot(slotIndex: Int, focusDrawerAfterTap: Boolean = false) {
        if (contentMode != DashContentMode.ANDROID_AUTO) return
        val centerY = RIGHT_DOCK_SLOT_CENTERS_Y[slotIndex.coerceIn(0, RIGHT_DOCK_SLOT_CENTERS_Y.lastIndex)]
        sourceScope.launch {
            aaClient.sendSafeAreaTouch(
                actionMasked = MotionEvent.ACTION_DOWN,
                actionIndex = 0,
                pointers = listOf(Triple(0, RIGHT_DOCK_CENTER_X, centerY)),
            )
            delay(42L)
            aaClient.sendSafeAreaTouch(
                actionMasked = MotionEvent.ACTION_UP,
                actionIndex = 0,
                pointers = listOf(Triple(0, RIGHT_DOCK_CENTER_X, centerY)),
            )
            if (focusDrawerAfterTap) {
                // Wait for AA App Drawer open animation to finish, wake rotary focus (lands on
                // top-left OpenDash-AA Exit icon), then advance once to skip onto the first real app.
                delay(480L)
                aaClient.sendRotaryDelta(+1)
                delay(160L)
                aaClient.sendRotaryDelta(+1)
            }
        }
    }

    private fun drawDockHighlightIfActive(bmp: Bitmap) {
        val usable = safeArea.usableContentRect(bmp.width, bmp.height)
        if (isInAppDrawerProvider?.invoke() == true) {
            dockHighlightRect.set(
                (usable.left + 2f).coerceIn(1f, bmp.width - 2f),
                (usable.top + 2f).coerceIn(1f, bmp.height - 2f),
                (usable.left + usable.width * 0.902f).coerceIn(2f, bmp.width - 1f),
                (usable.bottom - 2f).coerceIn(2f, bmp.height - 1f),
            )
            val canvas = Canvas(bmp)
            canvas.drawRoundRect(dockHighlightRect, 8f, 8f, drawerActiveBorderPaint)
            return
        }
        val slot = dockHighlightSlotProvider?.invoke() ?: return
        if (slot !in RIGHT_DOCK_SLOT_CENTERS_Y.indices) return
        val left = usable.left + usable.width * RIGHT_DOCK_BOX_LEFT_X
        val right = usable.left + usable.width * RIGHT_DOCK_BOX_RIGHT_X
        val centerY = usable.top + usable.height * RIGHT_DOCK_SLOT_CENTERS_Y[slot]
        val halfH = usable.height * RIGHT_DOCK_BOX_HALF_H
        dockHighlightRect.set(
            left.coerceIn(1f, bmp.width - 2f),
            (centerY - halfH).coerceIn(1f, bmp.height - 2f),
            right.coerceIn(2f, bmp.width - 1f),
            (centerY + halfH).coerceIn(2f, bmp.height - 1f),
        )
        val canvas = Canvas(bmp)
        canvas.drawRoundRect(dockHighlightRect, 8f, 8f, dockHighlightFillPaint)
        canvas.drawRoundRect(dockHighlightRect, 8f, 8f, dockHighlightStrokePaint)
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
                drawDockHighlightIfActive(frameBmp)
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
        // Normalized coordinates inside the active (un-margined) Android Auto canvas for the
        // 4 right-hand Coolwalk dock icons (measured on 480x234 / 1280x720@256dpi Yamaha TFT):
        // 0 = Top App, 1 = Second App, 2 = All Apps / Split-screen, 3 = Gemini / Assistant.
        private const val RIGHT_DOCK_CENTER_X = 0.955f
        private const val RIGHT_DOCK_BOX_LEFT_X = 0.908f
        private const val RIGHT_DOCK_BOX_RIGHT_X = 0.996f
        private const val RIGHT_DOCK_BOX_HALF_H = 0.068f
        private val RIGHT_DOCK_SLOT_CENTERS_Y = floatArrayOf(0.42f, 0.58f, 0.735f, 0.88f)
    }
}
