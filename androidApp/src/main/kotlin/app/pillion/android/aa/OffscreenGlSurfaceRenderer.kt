package app.pillion.android.aa

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import app.pillion.core.display.DashViewportSpec
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.IntPixelRect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless `EGL14` `PbufferSurface` renderer that receives hardware-decoded H.264 frames from
 * `MediaCodec` via `SurfaceTexture` (`GL_TEXTURE_EXTERNAL_OES`) and renders the cropped active
 * Android Auto region directly into [DisplaySafeArea.usableContentRect] of the bike's native
 * `1:1` viewport (`480×234` or `480×240`, `densityDpi = 160`) in a single GPU pass.
 *
 * Works 100% off-screen with the phone screen turned off and locked, with ZERO secondary
 * `Bitmap.createScaledBitmap` rescaling.
 */
internal class OffscreenGlSurfaceRenderer(
    initialViewportWidth: Int,
    initialViewportHeight: Int,
    initialSafeArea: DisplaySafeArea,
    initialSourceWidth: Int = 1280,
    initialSourceHeight: Int = 720,
    initialMarginWidth: Int = 0,
    initialMarginHeight: Int = 0,
) {
    @Volatile var viewportWidth: Int = initialViewportWidth
        private set
    @Volatile var viewportHeight: Int = initialViewportHeight
        private set
    @Volatile var safeArea: DisplaySafeArea = initialSafeArea
        private set
    @Volatile var sourceWidth: Int = initialSourceWidth
        private set
    @Volatile var sourceHeight: Int = initialSourceHeight
        private set
    @Volatile var marginWidth: Int = initialMarginWidth
        private set
    @Volatile var marginHeight: Int = initialMarginHeight
        private set

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTextureId: Int = 0
    private var programId: Int = 0
    private var aPositionLoc: Int = 0
    private var aTexCoordLoc: Int = 0
    private var uStMatrixLoc: Int = 0
    private var uTexLoc: Int = 0

    private var surfaceTexture: SurfaceTexture? = null
    @Volatile var inputSurface: Surface? = null
        private set

    private val stMatrix = FloatArray(16)
    private val quadPosBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            // NDC x, y. glReadPixels(0,0) maps y_gl=0 (ndc_y=-1) to row 0 (TOP) of Android Bitmap!
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f,
        ),
    )
    private val quadUvBuffer: FloatBuffer = createFloatBuffer(FloatArray(8))

    private var pixelReadBuffer: ByteBuffer? = null
    private var copyScratchBuffer: ByteBuffer? = null
    private val bitmapSwapLock = Any()
    private var frontBitmap: Bitmap? = null
    private var backBitmap: Bitmap? = null
    private var lastPreviewEmitMs: Long = 0L

    val renderedFrameSeq = AtomicLong(0L)

    private val _previewFlow = MutableStateFlow<Bitmap?>(null)
    val previewFlow: StateFlow<Bitmap?> = _previewFlow.asStateFlow()

    fun start(): Surface {
        inputSurface?.let { return it }
        val thread = HandlerThread("pillion-aa-gl").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        val latch = CountDownLatch(1)
        var initError: Throwable? = null
        handler.post {
            try {
                initEglAndGlLocked()
            } catch (t: Throwable) {
                initError = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        initError?.let { throw IllegalStateException("Offscreen EGL init failed", it) }
        return checkNotNull(inputSurface) { "Offscreen EGL inputSurface was not created" }
    }

    /**
     * Natively reconfigure target viewport (`480×234` vs `480×240`), safe-area insets, or AA video
     * margins on the GL thread — recreating the Pbuffer when dimensions change so output is always 1:1.
     */
    fun reconfigure(
        newViewportWidth: Int = viewportWidth,
        newViewportHeight: Int = viewportHeight,
        newSafeArea: DisplaySafeArea = safeArea,
        newSourceWidth: Int = sourceWidth,
        newSourceHeight: Int = sourceHeight,
        newMarginWidth: Int = marginWidth,
        newMarginHeight: Int = marginHeight,
    ) {
        val handler = glHandler
        if (handler == null) {
            viewportWidth = newViewportWidth
            viewportHeight = newViewportHeight
            safeArea = newSafeArea
            sourceWidth = newSourceWidth
            sourceHeight = newSourceHeight
            marginWidth = newMarginWidth
            marginHeight = newMarginHeight
            return
        }
        val waitForSync = Looper.myLooper() != handler.looper &&
            (newViewportWidth != viewportWidth || newViewportHeight != viewportHeight || newSafeArea != safeArea)
        val latch = if (waitForSync) CountDownLatch(1) else null
        handler.post {
            try {
                val sizeChanged = newViewportWidth != viewportWidth || newViewportHeight != viewportHeight
                val sourceChanged = newSourceWidth != sourceWidth || newSourceHeight != sourceHeight
                val geometryChanged = sizeChanged || sourceChanged ||
                    newSafeArea != safeArea || newMarginWidth != marginWidth || newMarginHeight != marginHeight
                val hadRenderedFrame = renderedFrameSeq.get() > 0L
                viewportWidth = newViewportWidth
                viewportHeight = newViewportHeight
                safeArea = newSafeArea
                sourceWidth = newSourceWidth
                sourceHeight = newSourceHeight
                marginWidth = newMarginWidth
                marginHeight = newMarginHeight
                if (sourceChanged) {
                    surfaceTexture?.setDefaultBufferSize(
                        newSourceWidth.coerceAtLeast(640),
                        newSourceHeight.coerceAtLeast(360),
                    )
                }
                updateUvCropBuffer()
                if (sizeChanged && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    recreatePbufferAndBitmapsLocked()
                }
                // Immediately re-composite the current OES video texture onto the Pbuffer so Safe Area
                // slider changes update both phone preview and outgoing 480x234 JPEG with zero delay!
                if (geometryChanged && hadRenderedFrame && eglSurface != EGL14.EGL_NO_SURFACE && oesTextureId != 0) {
                    drawCurrentTextureToPbufferLocked(forcePreviewEmit = true)
                }
            } finally {
                latch?.countDown()
            }
        }
        latch?.await(500, TimeUnit.MILLISECONDS)
    }

    /**
     * Copy the latest rendered native `1:1` frame matching `[expectedWidth] × [expectedHeight]`
     * into [reusableOut], or return `null` if no AA video frame at those dimensions has arrived yet.
     */
    fun copyLatestFrame(
        reusableOut: Bitmap?,
        expectedWidth: Int = viewportWidth,
        expectedHeight: Int = viewportHeight,
    ): Bitmap? {
        if (renderedFrameSeq.get() == 0L) return null
        synchronized(bitmapSwapLock) {
            val src = frontBitmap ?: return null
            if (src.width != expectedWidth || src.height != expectedHeight) return null
            val out = if (reusableOut != null &&
                !reusableOut.isRecycled &&
                reusableOut.width == src.width &&
                reusableOut.height == src.height
            ) {
                reusableOut
            } else {
                Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888).apply {
                    density = DashViewportSpec.NATIVE_1_TO_1_DPI
                }
            }
            var tmp = copyScratchBuffer
            if (tmp == null || tmp.capacity() != src.byteCount) {
                tmp = ByteBuffer.allocateDirect(src.byteCount)
                copyScratchBuffer = tmp
            }
            tmp.clear()
            src.copyPixelsToBuffer(tmp)
            tmp.rewind()
            out.copyPixelsFromBuffer(tmp)
            out.density = DashViewportSpec.NATIVE_1_TO_1_DPI
            return out
        }
    }

    /** Direct read-only snapshot calculation for touch coordinate normalization. */
    fun currentUsableRect(): IntPixelRect = safeArea.usableContentRect(viewportWidth, viewportHeight)

    fun release() {
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        if (handler != null && thread != null) {
            val latch = CountDownLatch(1)
            handler.post {
                try {
                    teardownGlLocked()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
            thread.quitSafely()
        }
        _previewFlow.value = null
    }

    private fun initEglAndGlLocked() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        recreatePbufferAndBitmapsLocked()
        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
        uTexLoc = GLES20.glGetUniformLocation(programId, "sTexture")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        updateUvCropBuffer()

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(sourceWidth.coerceAtLeast(640), sourceHeight.coerceAtLeast(360))
        st.setOnFrameAvailableListener({ renderAvailableFrameLocked() }, glHandler)
        surfaceTexture = st
        inputSurface = Surface(st)
        Log.i(TAG, "Offscreen EGL initialized at native ${viewportWidth}x${viewportHeight} (160 DPI)")
    }

    private fun recreatePbufferAndBitmapsLocked() {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        val w = viewportWidth.coerceAtLeast(64)
        val h = viewportHeight.coerceAtLeast(64)
        val surfAttribs = intArrayOf(
            EGL14.EGL_WIDTH, w,
            EGL14.EGL_HEIGHT, h,
            EGL14.EGL_NONE,
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, surfAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface(${w}x${h}) failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

        synchronized(bitmapSwapLock) {
            pixelReadBuffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            copyScratchBuffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            frontBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                density = DashViewportSpec.NATIVE_1_TO_1_DPI
            }
            backBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                density = DashViewportSpec.NATIVE_1_TO_1_DPI
            }
            renderedFrameSeq.set(0L)
        }
        Log.i(TAG, "Offscreen Pbuffer configured natively for ${w}x${h} (zero secondary scaling)")
    }

    private fun updateUvCropBuffer() {
        val sw = sourceWidth.coerceAtLeast(1).toFloat()
        val sh = sourceHeight.coerceAtLeast(1).toFloat()
        val cropX = ((marginWidth.coerceAtLeast(0) / 2f) / sw).coerceIn(0f, 0.45f)
        val cropY = ((marginHeight.coerceAtLeast(0) / 2f) / sh).coerceIn(0f, 0.45f)
        val uLeft = cropX
        val uRight = 1.0f - cropX
        val vTop = 1.0f - cropY
        val vBottom = cropY
        val uvs = floatArrayOf(
            uLeft,  vTop,
            uRight, vTop,
            uLeft,  vBottom,
            uRight, vBottom,
        )
        quadUvBuffer.clear()
        quadUvBuffer.put(uvs)
        quadUvBuffer.position(0)
    }

    private fun renderAvailableFrameLocked() {
        val st = surfaceTexture ?: return
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            drawCurrentTextureToPbufferLocked(forcePreviewEmit = false)
        } catch (t: Throwable) {
            Log.w(TAG, "Frame render error", t)
        }
    }

    private fun drawCurrentTextureToPbufferLocked(forcePreviewEmit: Boolean) {
        if (eglSurface == EGL14.EGL_NO_SURFACE || programId == 0 || oesTextureId == 0) return
        try {
            val w = viewportWidth
            val h = viewportHeight
            val usable = safeArea.usableContentRect(w, h)

            // 1. Clear full native viewport (including left OEM +/- exclusion band & outer insets) to pure black
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            // 2. Render cropped active AA area directly into usableContentRect (1 GPU pass, 0 secondary scaling)
            GLES20.glViewport(usable.left, usable.top, usable.width, usable.height)
            GLES20.glUseProgram(programId)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniform1i(uTexLoc, 0)
            GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)

            quadPosBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aPositionLoc)
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quadPosBuffer)

            quadUvBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aTexCoordLoc)
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadUvBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            val buf = pixelReadBuffer ?: return
            buf.rewind()
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()

            val now = SystemClock.elapsedRealtime()
            var emitPreview: Bitmap? = null
            synchronized(bitmapSwapLock) {
                val target = backBitmap ?: return
                if (target.width == w && target.height == h) {
                    target.copyPixelsFromBuffer(buf)
                    backBitmap = frontBitmap
                    frontBitmap = target
                    val seq = renderedFrameSeq.incrementAndGet()

                    // Emit frame #1 / explicit geometry updates immediately + throttle subsequent Compose preview updates to ~15 FPS (66ms)
                    if (forcePreviewEmit || seq == 1L || now - lastPreviewEmitMs >= 66L) {
                        lastPreviewEmitMs = now
                        val copy = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                            density = DashViewportSpec.NATIVE_1_TO_1_DPI
                        }
                        buf.rewind()
                        copy.copyPixelsFromBuffer(buf)
                        emitPreview = copy
                    }
                }
            }
            if (emitPreview != null) {
                _previewFlow.value = emitPreview
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Pbuffer draw error", t)
        }
    }

    private fun teardownGlLocked() {
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    companion object {
        private const val TAG = "PillionAA-GL"

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uSTMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private fun createFloatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val info = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                error("GL shader compile failed: $info")
            }
            return shader
        }

        private fun createProgram(vsSource: String, fsSource: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
            if (linked[0] == 0) {
                val info = GLES20.glGetProgramInfoLog(prog)
                GLES20.glDeleteProgram(prog)
                error("GL program link failed: $info")
            }
            return prog
        }
    }
}
