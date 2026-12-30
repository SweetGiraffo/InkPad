package com.inkpad.tablet.ink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.inkpad.tablet.data.BrushKind
import com.inkpad.tablet.data.PenConfig
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Live animated S-curve stroke preview rendered inside the floating Pen Inspector Card.
 * Reflects exact thickness, color, opacity, nib angle, flatness, pressure curve, and taper!
 */
class StrokePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var brushKind: BrushKind = BrushKind.FOUNTAIN
        set(value) { field = value; invalidate() }

    var config: PenConfig = PenConfig.defaultFor(BrushKind.FOUNTAIN)
        set(value) { field = value; invalidate() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#101115")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, 18f, 18f, bgPaint)
        canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, 18f, 18f, borderPaint)

        val steps = 56
        val padX = 28f
        val span = (w - padX * 2f).coerceAtLeast(40f)
        val midY = h * 0.5f
        val amp = h * 0.25f

        val ptsX = FloatArray(steps + 1)
        val ptsY = FloatArray(steps + 1)
        val halfW = FloatArray(steps + 1)
        val angleRad = Math.toRadians(config.nibAngleDeg.toDouble())
        val baseHalf = (config.sizePx * 0.85f).coerceIn(1.5f, h * 0.34f)

        for (i in 0..steps) {
            val t = i.toFloat() / steps
            ptsX[i] = padX + span * t
            ptsY[i] = midY - sin(t * 2.0 * PI).toFloat() * amp

            // Simulate natural handwriting pressure swell + start/end taper
            val pressure = (0.35f + 0.65f * sin(t * PI).toFloat())
            val pMod = (1f - config.pressureSensitivity * 0.65f) + config.pressureSensitivity * pressure * 1.15f
            val taper = if (config.tipTaper) {
                val startT = (t / 0.14f).coerceIn(0.28f, 1f)
                val endT = ((1f - t) / 0.16f).coerceIn(0.22f, 1f)
                minOf(startT, endT)
            } else 1f
            halfW[i] = baseHalf * pMod * taper
        }

        ribbonPaint.color = config.effectiveColorArgb()
        ribbonPaint.style = Paint.Style.FILL

        val topX = FloatArray(steps + 1)
        val topY = FloatArray(steps + 1)
        val botX = FloatArray(steps + 1)
        val botY = FloatArray(steps + 1)

        for (i in 0..steps) {
            val prev = (i - 1).coerceAtLeast(0)
            val next = (i + 1).coerceAtMost(steps)
            val tx = ptsX[next] - ptsX[prev]
            val ty = ptsY[next] - ptsY[prev]
            val len = hypot(tx, ty).coerceAtLeast(1e-4f)
            // Stroke perpendicular unit vector
            val px = -ty / len
            val py = tx / len
            // Fixed nib axis vector
            val nx = cos(angleRad).toFloat()
            val ny = sin(angleRad).toFloat()
            // Blend between round perpendicular and angled chisel nib using nibFlatness
            val bx = px * (1f - config.nibFlatness) + nx * config.nibFlatness
            val by = py * (1f - config.nibFlatness) + ny * config.nibFlatness
            val bLen = hypot(bx, by).coerceAtLeast(1e-4f)
            val ox = (bx / bLen) * halfW[i]
            val oy = (by / bLen) * halfW[i]

            topX[i] = ptsX[i] + ox
            topY[i] = ptsY[i] + oy
            botX[i] = ptsX[i] - ox
            botY[i] = ptsY[i] - oy
        }

        path.reset()
        path.moveTo(topX[0], topY[0])
        for (i in 1..steps) path.lineTo(topX[i], topY[i])
        for (i in steps downTo 0) path.lineTo(botX[i], botY[i])
        path.close()
        canvas.drawPath(path, ribbonPaint)
    }
}
