package com.inkpad.tablet.ink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.inkpad.tablet.data.PaperTemplate
import com.inkpad.tablet.data.PaperTheme

/**
 * Generates crisp miniature visual previews of paper templates across all PaperThemes
 * (AMOLED Black, Charcoal, Slate, Cream, Paper White).
 */
object TemplatePreview {

    fun render(
        template: PaperTemplate,
        widthPx: Int = 260,
        heightPx: Int = 180,
        theme: PaperTheme = PaperTheme.AMOLED
    ): Bitmap {
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(theme.pageColor)

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.borderColor
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.dotColor
            style = Paint.Style.FILL
        }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.lineColor
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
        }
        val cornell = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.marginColor
            style = Paint.Style.STROKE
            strokeWidth = 2.0f
        }

        val step = (minOf(widthPx, heightPx) / 7f).coerceAtLeast(14f)
        when (template) {
            PaperTemplate.BLANK -> Unit
            PaperTemplate.DOT_GRID -> {
                var y = step
                while (y < heightPx - 6f) {
                    var x = step
                    while (x < widthPx - 6f) {
                        c.drawCircle(x, y, 2.0f, dot)
                        x += step
                    }
                    y += step
                }
            }
            PaperTemplate.RULED -> {
                var y = step * 1.4f
                while (y < heightPx - 8f) {
                    c.drawLine(14f, y, widthPx - 14f, y, line)
                    y += step
                }
            }
            PaperTemplate.SQUARE_GRID -> {
                var y = step
                while (y < heightPx - 6f) {
                    c.drawLine(0f, y, widthPx.toFloat(), y, line)
                    y += step
                }
                var x = step
                while (x < widthPx - 6f) {
                    c.drawLine(x, 0f, x, heightPx.toFloat(), line)
                    x += step
                }
            }
            PaperTemplate.CORNELL -> {
                val cueX = widthPx * 0.25f
                val summaryY = heightPx * 0.79f
                val headerY = heightPx * 0.16f
                c.drawLine(0f, headerY, widthPx.toFloat(), headerY, cornell)
                var y = headerY + step
                while (y < summaryY) {
                    c.drawLine(cueX + 4f, y, widthPx - 10f, y, line)
                    y += step
                }
                c.drawLine(cueX, headerY, cueX, summaryY, cornell)
                c.drawLine(0f, summaryY, widthPx.toFloat(), summaryY, cornell)
            }
        }
        c.drawRoundRect(RectF(1.5f, 1.5f, widthPx - 1.5f, heightPx - 1.5f), 12f, 12f, border)
        return bmp
    }
}
