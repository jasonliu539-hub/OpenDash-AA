package app.pillion.android.aa

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import app.pillion.core.display.DashViewportSpec
import app.pillion.core.display.DisplaySafeArea

/**
 * 1:1 Pixel-Perfect Sharpness & OEM Firmware Overlay Calibration Test Page renderer.
 *
 * Rendered strictly at `densityDpi = 160` (`1dp == 1px`, integer pixel coordinates, 8×8 DCT-block
 * aligned sharpness swatches so baseline JPEG stays ~10–12 KB and streams at 12–15 FPS over ~145 KB/s
 * Bluetooth SPP without sacrificing 1px luma sharpness):
 * 1. **4-Edge Overscan / Status-Bar Crop Detection**: `1px` red outer border + inward `4px` ticks (`4, 8, 12px`).
 * 2. **Left OEM `+`/`-` Overlay Coordinate Ruler (`x = 0..100, y = 0..H`)**: high-contrast cyan (`10px`)
 *    & yellow (`20px`) pixel grid with unobstructed coordinate numbers (`X: 20, 40, 60, 80, 100`,
 *    `Y: 40, 80, 120, 160, 200`) and magenta `leftOverlayExclusionRect` preview outline.
 * 3. **1:1 Pixel-Perfect Sharpness Zone**: 8px-aligned `1px` & `2px` B&W alternating horizontal/vertical
 *    lines + `1px` & `2px` checkerboards, plus `12px`, `14px`, `16px`, `20px` bold Traditional Chinese
 *    road-name samples and bold speed / distance digits inside `DisplaySafeArea.usableContentRect`.
 */
internal class CalibrationFrameRenderer {

    private var cachedBitmap: Bitmap? = null
    private var lastConfigKey: String? = null

    private val strokePaint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    private val fillPaint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }

    private val rulerLabelPaint = Paint().apply {
        isAntiAlias = true
        isSubpixelText = false
        hinting = Paint.HINTING_ON
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 9f
    }

    private val zhTextPaint = Paint().apply {
        isAntiAlias = true
        isSubpixelText = false
        hinting = Paint.HINTING_ON
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    @Synchronized
    fun render(
        width: Int,
        height: Int,
        safeArea: DisplaySafeArea,
        jpegQualityHint: Int,
    ): Bitmap {
        val key = "${width}x${height}|${safeArea}|q=$jpegQualityHint"
        val existing = cachedBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height && key == lastConfigKey) {
            return existing
        }

        val bmp = if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            existing
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                density = DashViewportSpec.NATIVE_1_TO_1_DPI
            }
        }
        bmp.density = DashViewportSpec.NATIVE_1_TO_1_DPI
        val canvas = Canvas(bmp).apply {
            density = DashViewportSpec.NATIVE_1_TO_1_DPI
        }

        // 0. Pure dark background (uniform zero-chroma DC blocks for ultra-clean JPEG compression)
        fillPaint.color = Color.rgb(8, 10, 14)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)

        // 1. Left `+` / `-` OEM Overlay Coordinate Ruler (x = 0..100, y = 0..height)
        val gridMaxX = 100.coerceAtMost(width - 1)

        // 10px fine cyan dotted lines (2px on / 2px off keeps visual 10px grid clear while cutting chroma DCT load)
        fillPaint.color = Color.rgb(0, 175, 200)
        var gx = 10
        while (gx <= gridMaxX) {
            if (gx % 20 != 0) {
                var py = 2
                while (py < height - 2) {
                    canvas.drawRect(gx.toFloat(), py.toFloat(), (gx + 1).toFloat(), (py + 2).toFloat(), fillPaint)
                    py += 4
                }
            }
            gx += 10
        }
        var gy = 10
        while (gy < height) {
            if (gy % 20 != 0) {
                var px = 2
                while (px < gridMaxX) {
                    canvas.drawRect(px.toFloat(), gy.toFloat(), (px + 2).toFloat(), (gy + 1).toFloat(), fillPaint)
                    px += 4
                }
            }
            gy += 10
        }

        // 20px solid bright yellow lines
        fillPaint.color = Color.rgb(255, 220, 40)
        gx = 20
        while (gx <= gridMaxX) {
            canvas.drawRect(gx.toFloat(), 1f, (gx + 1).toFloat(), (height - 1).toFloat(), fillPaint)
            gx += 20
        }
        gy = 20
        while (gy < height) {
            canvas.drawRect(1f, gy.toFloat(), gridMaxX.toFloat(), (gy + 1).toFloat(), fillPaint)
            gy += 20
        }

        // Unobstructed X-axis labels (20, 40, 60, 80, 100) at top (y=16) & bottom (y=height-8)
        rulerLabelPaint.color = Color.rgb(255, 245, 130)
        for (xLabel in intArrayOf(20, 40, 60, 80, 100)) {
            if (xLabel <= gridMaxX) {
                val txt = xLabel.toString()
                val tx = (xLabel - 6).coerceAtLeast(2).toFloat()
                drawLabelWithDarkBacking(canvas, txt, tx, 16f, rulerLabelPaint)
                drawLabelWithDarkBacking(canvas, txt, tx, (height - 8).toFloat(), rulerLabelPaint)
            }
        }
        // Unobstructed Y-axis labels (40, 80, 120, 160, 200) placed at x = 73..98
        rulerLabelPaint.color = Color.rgb(110, 245, 255)
        for (yLabel in intArrayOf(40, 80, 120, 160, 200)) {
            if (yLabel < height - 6) {
                drawLabelWithDarkBacking(canvas, "Y$yLabel", 73f, (yLabel + 3).toFloat(), rulerLabelPaint)
            }
        }

        // Highlight configured leftOverlayExclusionRect (magenta 1px outline)
        safeArea.leftOverlayExclusionRect?.let { excl ->
            strokePaint.color = Color.rgb(255, 64, 180)
            canvas.drawRect(
                excl.left.toFloat() + 0.5f,
                excl.top.toFloat() + 0.5f,
                (excl.right - 1).toFloat() + 0.5f,
                (excl.bottom - 1).toFloat() + 0.5f,
                strokePaint,
            )
        }

        // 2. Usable Safe-Area Boundary (green 1px frame) & Right-side Sharpness Inspection Area
        val usable = safeArea.usableContentRect(width, height)
        strokePaint.color = Color.rgb(46, 213, 115)
        canvas.drawRect(
            usable.left.toFloat() + 0.5f,
            usable.top.toFloat() + 0.5f,
            (usable.right - 1).toFloat() + 0.5f,
            (usable.bottom - 1).toFloat() + 0.5f,
            strokePaint,
        )

        val panelLeft = maxOf(usable.left + 8, 112)
        val panelTop = maxOf(usable.top + 8, 10)
        val panelRight = (usable.right - 8).coerceAtLeast(panelLeft + 120)

        // Header badge: native resolution + safe area + 1:1 status
        zhTextPaint.textSize = 11f
        zhTextPaint.color = Color.rgb(120, 225, 255)
        canvas.drawText(
            "1:1 PIXEL-PERFECT ${width}×${height} | SafeX=${usable.left}..${usable.right} Y=${usable.top}..${usable.bottom}",
            panelLeft.toFloat(),
            (panelTop + 10).toFloat(),
            zhTextPaint,
        )

        // 3. 8px-DCT-aligned 1px & 2px B&W Alternating Stripes + Checkerboards (top-right block)
        val rawPatX = (panelRight - 80).coerceAtLeast(panelLeft + 224)
        val patX = (rawPatX / 8) * 8
        val patY = ((panelTop + 22) / 8) * 8
        drawSharpnessPatterns(canvas, patX, patY)

        // 4. Traditional Chinese Street-Name Typography Ladder (12px / 14px / 16px / 20px Bold)
        var cursorY = panelTop + 30
        val samples = listOf(
            12 to "12px 忠孝東路四段 · 市民大道口",
            14 to "14px 建國高架道路 · 辛亥路二段",
            16 to "16px 環東大道 → 基隆路一段",
            20 to "20px 右轉 復興南路一段",
        )
        for ((pxSize, sampleText) in samples) {
            zhTextPaint.textSize = pxSize.toFloat()
            zhTextPaint.color = Color.WHITE
            cursorY += pxSize + 5
            canvas.drawText(sampleText, panelLeft.toFloat(), cursorY.toFloat(), zhTextPaint)
        }

        // 5. High-contrast Bold Speed & Turn Distance readout at bottom of safe area
        val bottomRowY = (usable.bottom - 14).coerceAtLeast(cursorY + 30)
        fillPaint.color = Color.rgb(16, 76, 54)
        canvas.drawRect(panelLeft.toFloat(), (bottomRowY - 26).toFloat(), (panelLeft + 152).toFloat(), (bottomRowY + 6).toFloat(), fillPaint)

        zhTextPaint.textSize = 22f
        zhTextPaint.color = Color.rgb(126, 255, 178)
        canvas.drawText("350 m", (panelLeft + 8).toFloat(), (bottomRowY - 2).toFloat(), zhTextPaint)

        zhTextPaint.textSize = 13f
        zhTextPaint.color = Color.WHITE
        canvas.drawText("前方測速 60", (panelLeft + 82).toFloat(), (bottomRowY - 4).toFloat(), zhTextPaint)

        val speedBoxLeft = (panelRight - 112).coerceAtLeast(panelLeft + 168)
        fillPaint.color = Color.rgb(24, 30, 40)
        canvas.drawRect(speedBoxLeft.toFloat(), (bottomRowY - 28).toFloat(), (speedBoxLeft + 108).toFloat(), (bottomRowY + 6).toFloat(), fillPaint)
        zhTextPaint.textSize = 24f
        zhTextPaint.color = Color.rgb(255, 224, 102)
        canvas.drawText("78", (speedBoxLeft + 8).toFloat(), (bottomRowY - 2).toFloat(), zhTextPaint)
        zhTextPaint.textSize = 12f
        zhTextPaint.color = Color.rgb(210, 218, 230)
        canvas.drawText("km/h · 160DPI", (speedBoxLeft + 42).toFloat(), (bottomRowY - 3).toFloat(), zhTextPaint)

        // 6. 4-Edge Overscan / Status-Bar Crop Detection (drawn LAST so nothing covers the outer 1px border!)
        fillPaint.color = Color.rgb(255, 38, 38)
        canvas.drawRect(0f, 0f, width.toFloat(), 1f, fillPaint)
        canvas.drawRect(0f, (height - 1).toFloat(), width.toFloat(), height.toFloat(), fillPaint)
        canvas.drawRect(0f, 0f, 1f, height.toFloat(), fillPaint)
        canvas.drawRect((width - 1).toFloat(), 0f, width.toFloat(), height.toFloat(), fillPaint)

        // Inward short tick marks every 4px (depths 4, 8, 12 px) along all 4 edges
        val tickColorA = Color.rgb(255, 95, 95)
        val tickColorB = Color.rgb(255, 205, 80)
        for (tx in intArrayOf(64, 160, 240, 320, 416)) {
            if (tx < width - 16) {
                for (depth in intArrayOf(4, 8, 12)) {
                    fillPaint.color = if (depth == 8) tickColorB else tickColorA
                    canvas.drawRect((tx - 3).toFloat(), depth.toFloat(), (tx + 4).toFloat(), (depth + 1).toFloat(), fillPaint)
                    val by = height - 1 - depth
                    canvas.drawRect((tx - 3).toFloat(), by.toFloat(), (tx + 4).toFloat(), (by + 1).toFloat(), fillPaint)
                }
            }
        }
        for (ty in intArrayOf(32, 96, height / 2, height - 96, height - 32)) {
            if (ty in 16..(height - 16)) {
                for (depth in intArrayOf(4, 8, 12)) {
                    fillPaint.color = if (depth == 8) tickColorB else tickColorA
                    canvas.drawRect(depth.toFloat(), (ty - 3).toFloat(), (depth + 1).toFloat(), (ty + 4).toFloat(), fillPaint)
                    val rx = width - 1 - depth
                    canvas.drawRect(rx.toFloat(), (ty - 3).toFloat(), (rx + 1).toFloat(), (ty + 4).toFloat(), fillPaint)
                }
            }
        }

        cachedBitmap = bmp
        lastConfigKey = key
        return bmp
    }

    private fun drawSharpnessPatterns(canvas: Canvas, startX: Int, startY: Int) {
        // Multiples of 8 px so each high-frequency pattern sits cleanly inside its own 8x8 JPEG DCT blocks!
        val boxW = 32
        val boxH = 24
        val gap = 8

        drawVerticalStripes(canvas, startX, startY, boxW, boxH, step = 1)
        drawTinyTag(canvas, "1px", startX, startY - 2)

        drawVerticalStripes(canvas, startX + boxW + gap, startY, boxW, boxH, step = 2)
        drawTinyTag(canvas, "2px", startX + boxW + gap, startY - 2)

        val row2Y = startY + boxH + gap
        drawHorizontalStripes(canvas, startX, row2Y, boxW, boxH, step = 1)

        drawCheckerboard(canvas, startX + boxW + gap, row2Y, boxW / 2, boxH, cell = 1)
        drawCheckerboard(canvas, startX + boxW + gap + boxW / 2, row2Y, boxW / 2, boxH, cell = 2)
    }

    private fun drawVerticalStripes(canvas: Canvas, x0: Int, y0: Int, w: Int, h: Int, step: Int) {
        var dx = 0
        while (dx < w) {
            val white = ((dx / step) and 1) == 0
            fillPaint.color = if (white) Color.WHITE else Color.BLACK
            val span = step.coerceAtMost(w - dx)
            canvas.drawRect((x0 + dx).toFloat(), y0.toFloat(), (x0 + dx + span).toFloat(), (y0 + h).toFloat(), fillPaint)
            dx += step
        }
    }

    private fun drawHorizontalStripes(canvas: Canvas, x0: Int, y0: Int, w: Int, h: Int, step: Int) {
        var dy = 0
        while (dy < h) {
            val white = ((dy / step) and 1) == 0
            fillPaint.color = if (white) Color.WHITE else Color.BLACK
            val span = step.coerceAtMost(h - dy)
            canvas.drawRect(x0.toFloat(), (y0 + dy).toFloat(), (x0 + w).toFloat(), (y0 + dy + span).toFloat(), fillPaint)
            dy += step
        }
    }

    private fun drawCheckerboard(canvas: Canvas, x0: Int, y0: Int, w: Int, h: Int, cell: Int) {
        var dy = 0
        while (dy < h) {
            val hSpan = cell.coerceAtMost(h - dy)
            var dx = 0
            while (dx < w) {
                val wSpan = cell.coerceAtMost(w - dx)
                val white = (((dx / cell) + (dy / cell)) and 1) == 0
                fillPaint.color = if (white) Color.WHITE else Color.BLACK
                canvas.drawRect(
                    (x0 + dx).toFloat(),
                    (y0 + dy).toFloat(),
                    (x0 + dx + wSpan).toFloat(),
                    (y0 + dy + hSpan).toFloat(),
                    fillPaint,
                )
                dx += cell
            }
            dy += cell
        }
    }

    private fun drawTinyTag(canvas: Canvas, text: String, x: Int, y: Int) {
        rulerLabelPaint.color = Color.rgb(255, 230, 80)
        canvas.drawText(text, x.toFloat(), y.toFloat(), rulerLabelPaint)
    }

    private fun drawLabelWithDarkBacking(canvas: Canvas, text: String, x: Float, y: Float, paint: Paint) {
        val tw = paint.measureText(text)
        val prevColor = fillPaint.color
        fillPaint.color = Color.argb(220, 8, 10, 14)
        canvas.drawRect(x - 1f, y - 8f, x + tw + 2f, y + 2f, fillPaint)
        fillPaint.color = prevColor
        canvas.drawText(text, x, y, paint)
    }
}
