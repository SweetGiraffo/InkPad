package com.inkpad.tablet.ink

import android.graphics.PointF
import android.graphics.RectF
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.inkpad.tablet.data.BrushKind
import kotlin.math.floor

/**
 * Spatial chunking grid (fixed tile size in world coordinates) with z-layer sorting.
 * Only strokes intersecting the current viewport bounds are rendered.
 */
class SpatialStrokeIndex(private val tileSize: Float = 512f) {

    data class Entry(
        val id: String,
        val stroke: Stroke,
        val brushKind: BrushKind,
        val colorArgb: Int,
        val baseColorArgb: Int,
        val size: Float,
        val nibAngleDeg: Float,
        val zLayer: Int,
        val bounds: RectF,
        val order: Long
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val grid = HashMap<Long, MutableSet<String>>()
    private var nextOrder = 0L

    val size: Int get() = entries.size

    fun clear() {
        entries.clear()
        grid.clear()
        nextOrder = 0L
    }

    fun add(
        id: String,
        stroke: Stroke,
        brushKind: BrushKind,
        colorArgb: Int,
        baseColorArgb: Int = colorArgb,
        nibAngleDeg: Float = 35f,
        bounds: RectF = StrokeSerializer.computeBounds(stroke)
    ): Entry {
        remove(id)
        val entry = Entry(
            id = id,
            stroke = stroke,
            brushKind = brushKind,
            colorArgb = colorArgb,
            baseColorArgb = baseColorArgb,
            size = stroke.brush.size,
            nibAngleDeg = nibAngleDeg,
            zLayer = BrushFactory.zLayerFor(brushKind),
            bounds = RectF(bounds),
            order = nextOrder++
        )
        entries[id] = entry
        forEachCell(entry.bounds) { key ->
            grid.getOrPut(key) { HashSet() }.add(id)
        }
        return entry
    }

    fun addDecoded(decoded: StrokeSerializer.DecodedStroke): Entry = add(
        id = decoded.id,
        stroke = decoded.stroke,
        brushKind = decoded.brushKind,
        colorArgb = decoded.colorArgb,
        baseColorArgb = decoded.baseColorArgb,
        nibAngleDeg = decoded.nibAngleDeg,
        bounds = decoded.bounds
    )

    fun remove(id: String): Entry? {
        val removed = entries.remove(id) ?: return null
        forEachCell(removed.bounds) { key ->
            val bucket = grid[key]
            if (bucket != null) {
                bucket.remove(id)
                if (bucket.isEmpty()) grid.remove(key)
            }
        }
        return removed
    }

    fun get(id: String): Entry? = entries[id]

    fun allEntries(): List<Entry> =
        entries.values.sortedWith(compareBy<Entry> { it.zLayer }.thenBy { it.order })

    /**
     * Queries all strokes whose bounding box intersects [viewport], sorted by zLayer then order
     * so highlighters (zLayer=0) ALWAYS render underneath ink (zLayer=1).
     */
    fun query(viewport: RectF): List<Entry> {
        val candidateIds = HashSet<String>()
        forEachCell(viewport) { key ->
            grid[key]?.let { candidateIds.addAll(it) }
        }
        if (candidateIds.isEmpty()) return emptyList()
        val result = ArrayList<Entry>(candidateIds.size)
        for (id in candidateIds) {
            val entry = entries[id] ?: continue
            if (RectF.intersects(entry.bounds, viewport)) {
                result.add(entry)
            }
        }
        result.sortWith(compareBy<Entry> { it.zLayer }.thenBy { it.order })
        return result
    }

    /**
     * Whole-stroke eraser circle hit-test.
     */
    fun hitTestCircle(worldX: Float, worldY: Float, radius: Float): List<Entry> {
        val searchBox = RectF(worldX - radius, worldY - radius, worldX + radius, worldY + radius)
        val candidates = query(searchBox)
        if (candidates.isEmpty()) return emptyList()

        val hits = ArrayList<Entry>()
        val pt = StrokeInput()
        for (entry in candidates) {
            val effectiveR = radius + entry.size * 0.5f
            val r2 = effectiveR * effectiveR
            val inputs = entry.stroke.inputs
            for (i in 0 until inputs.size) {
                inputs.populate(i, pt)
                val dx = pt.x - worldX
                val dy = pt.y - worldY
                if (dx * dx + dy * dy <= r2) {
                    hits.add(entry)
                    break
                }
            }
        }
        return hits
    }

    /**
     * Ray-casting polygon hit-test for Lasso selection.
     * Selects a stroke if any of its sample points fall inside the user-drawn polygon.
     */
    fun hitTestPolygon(polygon: List<PointF>): List<Entry> {
        if (polygon.size < 3) return emptyList()
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in polygon) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        val bbox = RectF(minX, minY, maxX, maxY)
        val candidates = query(bbox)
        val hits = ArrayList<Entry>()
        val pt = StrokeInput()
        for (entry in candidates) {
            val inputs = entry.stroke.inputs
            var matched = false
            for (i in 0 until inputs.size step 2) {
                inputs.populate(i, pt)
                if (pointInPolygon(pt.x, pt.y, polygon)) {
                    matched = true
                    break
                }
            }
            if (matched) hits.add(entry)
        }
        return hits
    }

    private fun pointInPolygon(x: Float, y: Float, poly: List<PointF>): Boolean {
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val xi = poly[i].x
            val yi = poly[i].y
            val xj = poly[j].x
            val yj = poly[j].y
            val intersect = ((yi > y) != (yj > y)) &&
                (x < (xj - xi) * (y - yi) / ((yj - yi).takeIf { it != 0f } ?: 1e-6f) + xi)
            if (intersect) inside = !inside
            j = i
        }
        return inside
    }

    private inline fun forEachCell(rect: RectF, action: (Long) -> Unit) {
        val minCx = floor(rect.left / tileSize).toInt()
        val maxCx = floor(rect.right / tileSize).toInt()
        val minCy = floor(rect.top / tileSize).toInt()
        val maxCy = floor(rect.bottom / tileSize).toInt()
        for (cx in minCx..maxCx) {
            for (cy in minCy..maxCy) {
                action(packKey(cx, cy))
            }
        }
    }

    private fun packKey(cx: Int, cy: Int): Long =
        (cx.toLong() shl 32) xor (cy.toLong() and 0xFFFFFFFFL)
}
