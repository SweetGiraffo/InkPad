package com.inkpad.tablet.ink

import android.graphics.RectF
import androidx.ink.brush.InputToolType
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.inkpad.tablet.data.BrushKind
import com.inkpad.tablet.data.StrokeEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Compact binary serializer for Jetpack Ink StrokeInputBatch objects.
 * Persists raw (x, y, elapsedTimeMillis, pressure, tilt, orientation) alongside brush metadata.
 */
object StrokeSerializer {

    fun toEntity(
        pageId: Long,
        stroke: Stroke,
        brushKind: BrushKind,
        colorArgb: Int,
        nibAngleDeg: Float = 35f,
        id: String = UUID.randomUUID().toString()
    ): StrokeEntity {
        val output = ByteArrayOutputStream()
        stroke.inputs.encode(output)
        val bounds = computeBounds(stroke)
        return StrokeEntity(
            id = id,
            pageId = pageId,
            inputBatchBytes = output.toByteArray(),
            brushKind = brushKind.key,
            brushColorArgb = colorArgb,
            brushSize = stroke.brush.size,
            brushEpsilon = stroke.brush.epsilon,
            nibAngleDeg = nibAngleDeg,
            zLayer = BrushFactory.zLayerFor(brushKind),
            minX = bounds.left,
            minY = bounds.top,
            maxX = bounds.right,
            maxY = bounds.bottom
        )
    }

    fun fromEntity(entity: StrokeEntity): DecodedStroke? {
        return try {
            val batch = StrokeInputBatch.decode(ByteArrayInputStream(entity.inputBatchBytes))
            val kind = BrushKind.fromKey(entity.brushKind)
            val brush = BrushFactory.createBrush(
                kind = kind,
                colorArgb = entity.brushColorArgb,
                size = entity.brushSize,
                epsilon = entity.brushEpsilon,
                nibAngleDeg = entity.nibAngleDeg
            )
            DecodedStroke(
                id = entity.id,
                stroke = Stroke(brush = brush, inputs = batch),
                brushKind = kind,
                colorArgb = BrushFactory.effectiveColor(kind, entity.brushColorArgb),
                baseColorArgb = entity.brushColorArgb,
                size = entity.brushSize,
                nibAngleDeg = entity.nibAngleDeg,
                zLayer = entity.zLayer,
                bounds = RectF(entity.minX, entity.minY, entity.maxX, entity.maxY)
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Builds a new StrokeInputBatch by applying translation & uniform scale
     * while preserving pressure, tilt, orientation, and timestamps.
     */
    fun transformStroke(
        source: Stroke,
        tx: Float,
        ty: Float,
        scale: Float,
        pivotX: Float,
        pivotY: Float,
        brushKind: BrushKind,
        colorArgb: Int,
        nibAngleDeg: Float = 38f
    ): Stroke {
        val input = StrokeInput()
        val out = MutableStrokeInputBatch()
        for (i in 0 until source.inputs.size) {
            source.inputs.populate(i, input)
            val nx = pivotX + (input.x - pivotX) * scale + tx
            val ny = pivotY + (input.y - pivotY) * scale + ty
            out.add(
                type = input.toolType,
                x = nx,
                y = ny,
                elapsedTimeMillis = input.elapsedTimeMillis,
                pressure = input.pressure,
                tiltRadians = input.tiltRadians,
                orientationRadians = input.orientationRadians
            )
        }
        val newSize = (source.brush.size * scale).coerceIn(1f, 80f)
        val newBrush = BrushFactory.createBrush(brushKind, colorArgb, newSize, source.brush.epsilon, nibAngleDeg)
        return Stroke(brush = newBrush, inputs = out)
    }

    /**
     * Builds a clean synthetic vector Stroke (used by Hold-to-Snap geometric shapes).
     */
    fun buildSyntheticStroke(
        points: List<Pair<Float, Float>>,
        brushKind: BrushKind,
        colorArgb: Int,
        size: Float
    ): Stroke {
        val out = MutableStrokeInputBatch()
        var t = 0L
        for ((x, y) in points) {
            out.add(
                type = InputToolType.STYLUS,
                x = x,
                y = y,
                elapsedTimeMillis = t,
                pressure = 0.55f,
                tiltRadians = 0f,
                orientationRadians = 0f
            )
            t += 8L
        }
        val brush = BrushFactory.createBrush(brushKind, colorArgb, size)
        return Stroke(brush = brush, inputs = out)
    }

    /**
     * Splits a stroke into sub-strokes removing points inside the eraser circle
     * (segment/pixel eraser mode).
     */
    fun eraseSegments(
        source: Stroke,
        worldX: Float,
        worldY: Float,
        radius: Float
    ): List<Stroke>? {
        val input = StrokeInput()
        val effectiveR = radius + source.brush.size * 0.45f
        val r2 = effectiveR * effectiveR
        var hitAny = false
        val segments = mutableListOf<MutableStrokeInputBatch>()
        var current: MutableStrokeInputBatch? = null

        for (i in 0 until source.inputs.size) {
            source.inputs.populate(i, input)
            val dx = input.x - worldX
            val dy = input.y - worldY
            val inside = (dx * dx + dy * dy) <= r2
            if (inside) {
                hitAny = true
                if (current != null) {
                    if (current.size >= 2) segments.add(current)
                    current = null
                }
            } else {
                if (current == null) current = MutableStrokeInputBatch()
                current.add(
                    type = input.toolType,
                    x = input.x,
                    y = input.y,
                    elapsedTimeMillis = input.elapsedTimeMillis,
                    pressure = input.pressure,
                    tiltRadians = input.tiltRadians,
                    orientationRadians = input.orientationRadians
                )
            }
        }
        if (current != null && current.size >= 2) segments.add(current)
        if (!hitAny) return null
        return segments.map { Stroke(brush = source.brush, inputs = it) }
    }

    fun computeBounds(stroke: Stroke): RectF {
        val box = stroke.shape.computeBoundingBox()
        if (box != null) {
            val pad = stroke.brush.size * 0.7f + 4f
            return RectF(box.xMin - pad, box.yMin - pad, box.xMax + pad, box.yMax + pad)
        }
        val input = StrokeInput()
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until stroke.inputs.size) {
            stroke.inputs.populate(i, input)
            if (input.x < minX) minX = input.x
            if (input.y < minY) minY = input.y
            if (input.x > maxX) maxX = input.x
            if (input.y > maxY) maxY = input.y
        }
        if (!minX.isFinite()) return RectF(0f, 0f, 0f, 0f)
        val pad = stroke.brush.size * 0.7f + 4f
        return RectF(minX - pad, minY - pad, maxX + pad, maxY + pad)
    }

    data class DecodedStroke(
        val id: String,
        val stroke: Stroke,
        val brushKind: BrushKind,
        val colorArgb: Int,
        val baseColorArgb: Int,
        val size: Float,
        val nibAngleDeg: Float,
        val zLayer: Int,
        val bounds: RectF
    )
}
