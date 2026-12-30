package com.inkpad.tablet.ink

import android.graphics.PointF
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.inkpad.tablet.data.BrushKind
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Recognizes rough hand-drawn strokes when the stylus is held still ~350ms at stroke end
 * and snaps them into clean vector Lines, Arrows, Rectangles, or Circles/Ellipses.
 */
object ShapeSnapper {

    fun trySnap(
        rawPoints: List<PointF>,
        brushKind: BrushKind,
        colorArgb: Int,
        brushSize: Float
    ): Stroke? {
        if (rawPoints.size < 6) return null

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var pathLen = 0f
        for (i in rawPoints.indices) {
            val p = rawPoints[i]
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
            if (i > 0) {
                pathLen += hypot(p.x - rawPoints[i - 1].x, p.y - rawPoints[i - 1].y)
            }
        }
        val diag = hypot(maxX - minX, maxY - minY)
        if (diag < 40f || pathLen < 40f) return null

        val first = rawPoints.first()
        val last = rawPoints.last()
        val endDist = hypot(last.x - first.x, last.y - first.y)
        val isClosed = endDist < (diag * 0.28f)

        // 1. Straight line (very low deviation from first->last segment)
        if (!isClosed && endDist / pathLen > 0.84f) {
            val snapped = sampleLine(first.x, first.y, last.x, last.y, 18)
            return StrokeSerializer.buildSyntheticStroke(snapped, brushKind, colorArgb, brushSize)
        }

        // 2. Simple Arrow detection: mostly straight main shaft + short reversal hook at end
        if (!isClosed && rawPoints.size >= 10) {
            val arrowPts = detectArrow(rawPoints, pathLen)
            if (arrowPts != null) {
                return StrokeSerializer.buildSyntheticStroke(arrowPts, brushKind, colorArgb, brushSize)
            }
        }

        // 3. Closed shapes: Circle/Ellipse vs Rectangle
        if (isClosed) {
            val cx = (minX + maxX) * 0.5f
            val cy = (minY + maxY) * 0.5f
            val rx = ((maxX - minX) * 0.5f).coerceAtLeast(10f)
            val ry = ((maxY - minY) * 0.5f).coerceAtLeast(10f)

            // Measure normalized radial variance against ellipse
            var radialErrSum = 0f
            for (p in rawPoints) {
                val nx = (p.x - cx) / rx
                val ny = (p.y - cy) / ry
                val d = sqrt(nx * nx + ny * ny)
                radialErrSum += kotlin.math.abs(d - 1f)
            }
            val meanRadialErr = radialErrSum / rawPoints.size

            // Measure edge proximity against bounding rectangle
            var rectErrSum = 0f
            for (p in rawPoints) {
                val dx = minOf(kotlin.math.abs(p.x - minX), kotlin.math.abs(p.x - maxX))
                val dy = minOf(kotlin.math.abs(p.y - minY), kotlin.math.abs(p.y - maxY))
                rectErrSum += minOf(dx, dy) / diag
            }
            val meanRectErr = rectErrSum / rawPoints.size

            if (meanRectErr < 0.085f && meanRectErr < meanRadialErr * 0.85f) {
                val rectPts = buildList {
                    addAll(sampleLine(minX, minY, maxX, minY, 10))
                    addAll(sampleLine(maxX, minY, maxX, maxY, 10))
                    addAll(sampleLine(maxX, maxY, minX, maxY, 10))
                    addAll(sampleLine(minX, maxY, minX, minY, 10))
                }
                return StrokeSerializer.buildSyntheticStroke(rectPts, brushKind, colorArgb, brushSize)
            } else if (meanRadialErr < 0.22f) {
                // Snap close-to-square ellipses into exact circles
                val aspect = rx / ry
                val finalRx = if (aspect in 0.82f..1.22f) (rx + ry) * 0.5f else rx
                val finalRy = if (aspect in 0.82f..1.22f) (rx + ry) * 0.5f else ry
                val steps = 40
                val circlePts = (0..steps).map { i ->
                    val a = 2.0 * PI * i / steps
                    (cx + cos(a) * finalRx).toFloat() to (cy + sin(a) * finalRy).toFloat()
                }
                return StrokeSerializer.buildSyntheticStroke(circlePts, brushKind, colorArgb, brushSize)
            }
        }

        // Fallback: if not closed and reasonably straight, still snap to line
        if (!isClosed && endDist / pathLen > 0.72f) {
            val snapped = sampleLine(first.x, first.y, last.x, last.y, 18)
            return StrokeSerializer.buildSyntheticStroke(snapped, brushKind, colorArgb, brushSize)
        }
        return null
    }

    private fun detectArrow(pts: List<PointF>, totalLen: Float): List<Pair<Float, Float>>? {
        val splitIdx = (pts.size * 0.78f).toInt().coerceIn(2, pts.size - 2)
        val start = pts.first()
        val tip = pts[splitIdx]
        val end = pts.last()

        val shaftLen = hypot(tip.x - start.x, tip.y - start.y)
        val hookLen = hypot(end.x - tip.x, end.y - tip.y)
        if (shaftLen < totalLen * 0.55f || hookLen < 16f || hookLen > shaftLen * 0.45f) return null

        val angle = atan2((tip.y - start.y).toDouble(), (tip.x - start.x).toDouble())
        val headLen = (shaftLen * 0.14f).coerceIn(18f, 44f)
        val wing1X = (tip.x - headLen * cos(angle - 0.5)).toFloat()
        val wing1Y = (tip.y - headLen * sin(angle - 0.5)).toFloat()
        val wing2X = (tip.x - headLen * cos(angle + 0.5)).toFloat()
        val wing2Y = (tip.y - headLen * sin(angle + 0.5)).toFloat()

        return buildList {
            addAll(sampleLine(start.x, start.y, tip.x, tip.y, 16))
            addAll(sampleLine(tip.x, tip.y, wing1X, wing1Y, 5))
            add(tip.x to tip.y)
            addAll(sampleLine(tip.x, tip.y, wing2X, wing2Y, 5))
        }
    }

    private fun sampleLine(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int): List<Pair<Float, Float>> {
        return (0..steps).map { i ->
            val t = i.toFloat() / steps
            (x0 + (x1 - x0) * t) to (y0 + (y1 - y0) * t)
        }
    }
}
