package app.pillion.android.aa

import android.graphics.Bitmap
import app.pillion.core.display.JpegEncodingPolicy
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Byte-budgeted adaptive static/dynamic baseline JPEG encoder for 131 PPI TFT dashboards over ~145 KB/s Bluetooth SPP.
 *
 * - Strictly asserts 1:1 native dimensions (`bitmap.width == expectedWidth && bitmap.height == expectedHeight`)
 *   with ZERO `createScaledBitmap` or secondary resampling.
 * - Subsamples pixels across the frame to classify motion and enforces per-frame Bluetooth SPP byte budgets
 *   so high-frequency scenes (such as the 1:1 Calibration Grid's 1px checkerboards + ruler grid) never bloat
 *   to 45 KB and throttle Bluetooth SPP down to 3 FPS:
 *   - **Static** (`0` sampled diff): encodes a crisp refinement frame up to `policy.staticHighQuality` (~88),
 *     stepping down smoothly if needed to fit `policy.maxStaticFrameBytes` (~12.2 KB -> 11–14 FPS on 145 KB/s BT),
 *     then caches the `ByteArray` for zero CPU overhead on subsequent ticks.
 *   - **Fast / Medium / Micro motion**: encodes at motion-adaptive quality capped by `policy.maxDynamicFrameBytes`
 *     (~10.0 KB -> 12–15 FPS during fast map turns).
 */
internal class AdaptiveJpegEncoder(
    initialPolicy: JpegEncodingPolicy = JpegEncodingPolicy(),
) {
    @Volatile var policy: JpegEncodingPolicy = initialPolicy
    @Volatile var lastSelectedQuality: Int = initialPolicy.staticHighQuality
        private set
    @Volatile var lastDiffPermille: Int = 0
        private set

    private val outStream = ByteArrayOutputStream(24 * 1024)
    private var rowBuffer = IntArray(0)
    private var previousSamples = IntArray(0)
    private var lastWidth = 0
    private var lastHeight = 0
    private var cachedStaticJpeg: ByteArray? = null
    private var staticRefinedSent = false

    @Synchronized
    fun reset() {
        previousSamples = IntArray(0)
        cachedStaticJpeg = null
        staticRefinedSent = false
    }

    @Synchronized
    fun encode(bitmap: Bitmap, expectedWidth: Int, expectedHeight: Int): ByteArray {
        require(bitmap.width == expectedWidth && bitmap.height == expectedHeight) {
            "1:1 Pixel-Perfect violation: got ${bitmap.width}x${bitmap.height}, expected native ${expectedWidth}x${expectedHeight}"
        }

        val currentPolicy = policy
        val w = bitmap.width
        val h = bitmap.height
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w
            lastHeight = h
            rowBuffer = IntArray(w)
            previousSamples = IntArray(0)
            cachedStaticJpeg = null
            staticRefinedSent = false
        }

        // Sample every 4th pixel horizontally and vertically (~1,755 samples on 480x234)
        val stepX = 4
        val stepY = 4
        val cols = (w + stepX - 1) / stepX
        val rows = (h + stepY - 1) / stepY
        val sampleCount = cols * rows
        val firstFrame = previousSamples.size != sampleCount
        if (firstFrame) {
            previousSamples = IntArray(sampleCount)
        }

        val tol = currentPolicy.perChannelDiffTolerance
        var changedCount = 0
        var idx = 0
        var y = 0
        while (y < h) {
            bitmap.getPixels(rowBuffer, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val px = rowBuffer[x]
                if (!firstFrame) {
                    val prev = previousSamples[idx]
                    val dr = abs(((px ushr 16) and 0xFF) - ((prev ushr 16) and 0xFF))
                    val dg = abs(((px ushr 8) and 0xFF) - ((prev ushr 8) and 0xFF))
                    val db = abs((px and 0xFF) - (prev and 0xFF))
                    if (dr > tol || dg > tol || db > tol) {
                        changedCount++
                    }
                }
                previousSamples[idx++] = px
                x += stepX
            }
            y += stepY
        }

        val diffPermille = if (firstFrame) 1000 else (changedCount * 1000) / sampleCount.coerceAtLeast(1)
        lastDiffPermille = diffPermille

        // Static scene: compute one crisp byte-budgeted refinement frame, then reuse cached bytes!
        if (!firstFrame && changedCount == 0) {
            val cached = cachedStaticJpeg
            if (staticRefinedSent && cached != null) {
                return cached
            }
            // Note: Q >= 90 disables 4:2:0 chroma subsampling in Android Skia and triples file size on
            // colored grids without improving 1:1 Y-luma sharpness. If > maxStaticFrameBytes, step down cleanly.
            val startQ = currentPolicy.staticHighQuality.coerceIn(40, 95)
            val refined = compressWithinBudget(
                bitmap = bitmap,
                initialQuality = startQ,
                minQuality = 44,
                maxBytes = currentPolicy.maxStaticFrameBytes,
                step = 6,
            )
            cachedStaticJpeg = refined
            staticRefinedSent = true
            return refined
        }

        staticRefinedSent = false
        cachedStaticJpeg = null
        val targetQuality = when {
            firstFrame -> currentPolicy.mediumMotionQuality
            diffPermille > currentPolicy.fastMotionThresholdPermille -> currentPolicy.fastMotionQuality
            diffPermille <= currentPolicy.microMotionThresholdPermille -> currentPolicy.microMotionQuality
            else -> currentPolicy.mediumMotionQuality
        }.coerceIn(25, 92)

        val maxBytes = if (diffPermille <= currentPolicy.microMotionThresholdPermille && !firstFrame) {
            currentPolicy.maxStaticFrameBytes
        } else {
            currentPolicy.maxDynamicFrameBytes
        }
        return compressWithinBudget(
            bitmap = bitmap,
            initialQuality = targetQuality,
            minQuality = 30,
            maxBytes = maxBytes,
            step = 8,
        )
    }

    private fun compressWithinBudget(
        bitmap: Bitmap,
        initialQuality: Int,
        minQuality: Int,
        maxBytes: Int,
        step: Int,
    ): ByteArray {
        // If initialQuality >= 90 blows the budget due to Skia's 4:4:4 switch, try 88 first before larger steps!
        var q = initialQuality
        var bytes = compressBaselineJpeg(bitmap, q)
        if (maxBytes <= 0 || bytes.size <= maxBytes) {
            lastSelectedQuality = q
            return bytes
        }
        if (q >= 90 && 88 >= minQuality) {
            q = 88
            bytes = compressBaselineJpeg(bitmap, q)
            if (bytes.size <= maxBytes) {
                lastSelectedQuality = q
                return bytes
            }
        }
        var attempts = 0
        while (bytes.size > maxBytes && q > minQuality && attempts < 8) {
            q = (q - step).coerceAtLeast(minQuality)
            bytes = compressBaselineJpeg(bitmap, q)
            attempts++
        }
        lastSelectedQuality = q
        return bytes
    }

    private fun compressBaselineJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        outStream.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
        return outStream.toByteArray()
    }
}
