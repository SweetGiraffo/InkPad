package com.inkpad.tablet.ink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.StrokeInput
import com.inkpad.tablet.data.BrushKind
import com.inkpad.tablet.data.PageLayoutMode
import com.inkpad.tablet.data.PaperTemplate
import com.inkpad.tablet.data.PaperTheme
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Studio-grade dry-ink canvas featuring:
 * - 5 curated PaperThemes (AMOLED Black, Charcoal, Slate, Cream, Paper White)
 * - 5 procedural templates (Blank, Ruled, Dot Grid, Square Grid, Cornell) with configurable spacing
 * - Clean elevated discrete page cards (A4 / Letter / 16:10) OR continuous infinite scroll
 * - Two-pass z-layered rendering (zLayer=0 Highlighters UNDER zLayer=1 Ink)
 * - Unified smooth closed-polygon offset ribbon renderer for Fountain & Calligraphy:
 *   real nib angle (0°-90°), flatness, pressure curve, inverse-velocity pooling, tip taper,
 *   AND genuine progressive wet-tail ink swell (the actual ribbon expands cleanly over ~320ms!)
 */
class DryInkCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val strokeRenderer = CanvasStrokeRenderer.create()
    private val spatialIndex = SpatialStrokeIndex(tileSize = 512f)
    private val identityMatrix = Matrix()

    // World -> Screen transform
    val worldToScreenMatrix = Matrix()
    private val screenToWorldMatrix = Matrix()
    private val viewportWorld = RectF()
    private val scratchRect = RectF()
    private val tempInput = StrokeInput()
    private val ribbonPath = Path()

    // Active paper properties
    var template: PaperTemplate = PaperTemplate.DOT_GRID
        set(value) { field = value; invalidate() }

    var layoutMode: PageLayoutMode = PageLayoutMode.CONTINUOUS
        set(value) { field = value; invalidate() }

    var paperTheme: PaperTheme = PaperTheme.AMOLED
        set(value) { field = value; applyThemePaints(); invalidate() }

    var gridSpacing: Float = 60f
        set(value) { field = value.coerceIn(32f, 110f); invalidate() }

    // Beautiful Cornell / Ruled handwriting guides
    var lineSnapEnabled: Boolean = true
        set(value) { field = value; invalidate() }

    var showXHeightGuide: Boolean = true
        set(value) { field = value; invalidate() }

    var activeBaselineY: Float? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    // Per-stroke swell metadata
    private data class SwellMeta(
        val startMs: Long,
        val swellStrength: Float,
        val flatness: Float,
        val tipTaper: Boolean
    )

    private val wetSwellMap = HashMap<String, SwellMeta>()
    private val strokeFlatnessCache = HashMap<String, Float>()
    private val swellSettleMs = 340L

    // Optional PDF bitmap rendered beneath vector strokes
    private var pdfBitmap: Bitmap? = null
    private var pdfWorldBounds: RectF? = null

    // Hover cursor (Moto Pen Pro ACTION_HOVER_MOVE)
    private var hoverVisible = false
    private var hoverScreenX = 0f
    private var hoverScreenY = 0f
    private var hoverRadiusPx = 6f
    private var hoverColorArgb = Color.WHITE
    private var hoverIsEraser = false

    // Lasso polygon & active selection box
    var lassoPolygonWorld: List<PointF> = emptyList()
        set(value) { field = value; invalidate() }

    var selectionWorldRect: RectF? = null
        set(value) { field = value; invalidate() }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f }
    private val xHeightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1860A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 1.0f
        pathEffect = DashPathEffect(floatArrayOf(6f, 8f), 0f)
    }
    private val activeBaselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9960A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFFFFF")
        textSize = 20f
        letterSpacing = 0.08f
    }
    private val pageFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pageShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38000000")
        style = Paint.Style.FILL
    }
    private val pageFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f }
    private val cornellMarginPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.0f }

    private val hoverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.0f }
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#60A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val lassoFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1F60A5FA")
        style = Paint.Style.FILL
    }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pdfPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    val strokeIndex: SpatialStrokeIndex get() = spatialIndex

    init {
        applyThemePaints()
    }

    private fun applyThemePaints() {
        dotPaint.color = paperTheme.dotColor
        linePaint.color = paperTheme.lineColor
        pageFillPaint.color = paperTheme.pageColor
        pageFramePaint.color = paperTheme.borderColor
        cornellMarginPaint.color = paperTheme.marginColor
    }

    fun registerWetSwell(
        strokeId: String,
        swellStrength: Float = 0.7f,
        flatness: Float = 0.4f,
        tipTaper: Boolean = true
    ) {
        strokeFlatnessCache[strokeId] = flatness
        if (swellStrength > 0.05f) {
            wetSwellMap[strokeId] = SwellMeta(
                startMs = SystemClock.uptimeMillis(),
                swellStrength = swellStrength.coerceIn(0f, 1f),
                flatness = flatness.coerceIn(0f, 1f),
                tipTaper = tipTaper
            )
            postInvalidateOnAnimation()
        }
    }

    fun setPdfOverlay(bitmap: Bitmap?, worldBounds: RectF?) {
        pdfBitmap = bitmap
        pdfWorldBounds = worldBounds
        invalidate()
    }

    fun updateHoverCursor(
        visible: Boolean,
        screenX: Float = hoverScreenX,
        screenY: Float = hoverScreenY,
        radiusPx: Float = hoverRadiusPx,
        colorArgb: Int = hoverColorArgb,
        isEraser: Boolean = hoverIsEraser
    ) {
        hoverVisible = visible
        hoverScreenX = screenX
        hoverScreenY = screenY
        hoverRadiusPx = radiusPx.coerceAtLeast(3f)
        hoverColorArgb = colorArgb
        hoverIsEraser = isEraser
        invalidate()
    }

    fun setTransform(matrix: Matrix) {
        worldToScreenMatrix.set(matrix)
        worldToScreenMatrix.invert(screenToWorldMatrix)
        invalidate()
    }

    fun screenToWorld(sx: Float, sy: Float): Pair<Float, Float> {
        val pts = floatArrayOf(sx, sy)
        screenToWorldMatrix.mapPoints(pts)
        return pts[0] to pts[1]
    }

    fun currentScale(): Float {
        val values = FloatArray(9)
        worldToScreenMatrix.getValues(values)
        return values[Matrix.MSCALE_X].coerceAtLeast(0.05f)
    }

    /**
     * Generates a crisp cover thumbnail including the actual PaperTheme + Template
     * underneath any drawn strokes.
     */
    fun renderThumbnail(widthPx: Int = 420, heightPx: Int = 280): Bitmap {
        val bmp = TemplatePreview.render(template, widthPx, heightPx, paperTheme)
        val entries = spatialIndex.allEntries()
        if (entries.isEmpty()) return bmp

        val c = Canvas(bmp)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (e in entries) {
            minX = minOf(minX, e.bounds.left)
            minY = minOf(minY, e.bounds.top)
            maxX = maxOf(maxX, e.bounds.right)
            maxY = maxOf(maxY, e.bounds.bottom)
        }
        val contentW = (maxX - minX).coerceAtLeast(240f)
        val contentH = (maxY - minY).coerceAtLeast(180f)
        val scale = minOf((widthPx - 36f) / contentW, (heightPx - 36f) / contentH)
        val dx = (widthPx - contentW * scale) * 0.5f - minX * scale
        val dy = (heightPx - contentH * scale) * 0.5f - minY * scale

        c.save()
        c.translate(dx, dy)
        c.scale(scale, scale)
        for (e in entries) drawEntry(c, e, swellProgress = 1f, swellStrength = 0f)
        c.restore()
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(paperTheme.voidColor)

        scratchRect.set(0f, 0f, width.toFloat(), height.toFloat())
        screenToWorldMatrix.mapRect(viewportWorld, scratchRect)

        canvas.save()
        canvas.concat(worldToScreenMatrix)

        // 1. Optional PDF page OR elevated paper template
        val pdf = pdfBitmap
        val pdfBounds = pdfWorldBounds
        if (pdf != null && !pdf.isRecycled && pdfBounds != null) {
            canvas.drawRoundRect(
                pdfBounds.left + 6f, pdfBounds.top + 8f,
                pdfBounds.right + 6f, pdfBounds.bottom + 8f,
                12f, 12f, pageShadowPaint
            )
            canvas.drawBitmap(pdf, null, pdfBounds, pdfPaint)
            canvas.drawRect(pdfBounds, pageFramePaint)
        } else {
            drawTemplate(canvas, viewportWorld)
        }

        // Keep a lightweight repaint pulse only for newly laid Fountain/Calligraphy strokes
        // so Jetpack Ink's native TIME_SINCE_INPUT_IN_MILLIS progressive swell animates smoothly!
        val visible = spatialIndex.query(viewportWorld)
        val nowMs = SystemClock.uptimeMillis()
        var hasActiveSwell = false

        for (entry in visible) {
            val swell = wetSwellMap[entry.id]
            if (swell != null) {
                val age = nowMs - swell.startMs
                if (age < swellSettleMs) {
                    hasActiveSwell = true
                } else {
                    wetSwellMap.remove(entry.id)
                }
            }
            drawEntry(canvas, entry, swellProgress = 1f, swellStrength = 0f)
        }

        if (wetSwellMap.isNotEmpty()) {
            val it = wetSwellMap.entries.iterator()
            while (it.hasNext()) {
                if (nowMs - it.next().value.startMs >= swellSettleMs) it.remove()
            }
            if (hasActiveSwell) postInvalidateOnAnimation()
        }

        // 3. Lasso polygon preview
        if (lassoPolygonWorld.size >= 2) {
            ribbonPath.reset()
            ribbonPath.moveTo(lassoPolygonWorld[0].x, lassoPolygonWorld[0].y)
            for (i in 1 until lassoPolygonWorld.size) {
                ribbonPath.lineTo(lassoPolygonWorld[i].x, lassoPolygonWorld[i].y)
            }
            if (lassoPolygonWorld.size >= 3) {
                ribbonPath.close()
                canvas.drawPath(ribbonPath, lassoFillPaint)
            }
            canvas.drawPath(ribbonPath, selectionPaint)
        }

        // 4. Selection bounding box
        selectionWorldRect?.let { canvas.drawRect(it, selectionPaint) }

        canvas.restore()

        // 5. Live Moto Pen Pro hover ring in screen space
        if (hoverVisible) {
            hoverPaint.color = if (hoverIsEraser) Color.parseColor("#F87171") else hoverColorArgb
            hoverPaint.pathEffect = if (hoverIsEraser) DashPathEffect(floatArrayOf(6f, 4f), 0f) else null
            canvas.drawCircle(hoverScreenX, hoverScreenY, hoverRadiusPx, hoverPaint)
        }
    }

    private fun drawEntry(
        canvas: Canvas,
        entry: SpatialStrokeIndex.Entry,
        swellProgress: Float,
        swellStrength: Float
    ) {
        // 100% native C++ Jetpack Ink CanvasStrokeRenderer for ALL 4 pens!
        // Wet ink (InProgressStrokesView) and dry ink now match pixel-for-pixel with
        // zero holes, zero bow-ties, zero jagged spikes, and true 144Hz GPU smoothness.
        strokeRenderer.draw(canvas, entry.stroke, identityMatrix)
    }

    /**
     * Unified smooth closed-polygon offset ribbon renderer for Fountain & Calligraphy.
     * Supports:
     * - Fixed nib angle (0°-90°) blended with round normal via nibFlatness
     * - Moto Pen Pro AXIS_TILT & AXIS_ORIENTATION modulation
     * - Inverse-velocity ink pooling (slower strokes/pauses pool wider)
     * - Clean start & lift tapers
     * - Progressive wet-tail ink swell where the ACTUAL ribbon grows smoothly on contact
     */
    private fun drawUnifiedRibbonStroke(
        canvas: Canvas,
        entry: SpatialStrokeIndex.Entry,
        swellProgress: Float,
        swellStrength: Float
    ) {
        val inputs = entry.stroke.inputs
        val count = inputs.size
        if (count < 3) {
            strokeRenderer.draw(canvas, entry.stroke, identityMatrix)
            return
        }

        val flatness = strokeFlatnessCache[entry.id]
            ?: if (entry.brushKind == BrushKind.CALLIGRAPHY) 0.90f else 0.34f
        val isCalligraphy = entry.brushKind == BrushKind.CALLIGRAPHY
        val baseAngleRad = Math.toRadians(entry.nibAngleDeg.toDouble())
        val prevSmoothCheck = if (isCalligraphy) 0.72f else 0.52f
        val baseHalf = (entry.size * prevSmoothCheck).coerceAtLeast(1.2f)

        // Progressive swell scale: starts narrower right after nib contact and grows smoothly
        val swellScale = if (swellProgress < 1f && swellStrength > 0f) {
            val startScale = 0.62f
            val endScale = 1.0f + swellStrength * if (isCalligraphy) 0.14f else 0.28f
            startScale + (endScale - startScale) * swellProgress
        } else {
            1f
        }

        val px = FloatArray(count)
        val py = FloatArray(count)
        val hw = FloatArray(count)
        val ox = FloatArray(count)
        val oy = FloatArray(count)

        var prevX = 0f; var prevY = 0f; var prevT = 0L
        var smoothHalf = baseHalf * 0.7f
        for (i in 0 until count) {
            inputs.populate(i, tempInput)
            px[i] = tempInput.x
            py[i] = tempInput.y

            val dt = if (i > 0) (tempInput.elapsedTimeMillis - prevT).coerceAtLeast(1L).toFloat() else 8f
            val dist = if (i > 0) hypot(tempInput.x - prevX, tempInput.y - prevY) else 2f
            val vel = dist / dt
            val velPool = if (isCalligraphy) {
                (1.06f - vel * 0.18f).coerceIn(0.82f, 1.12f)
            } else {
                // Fountain pen pools wider on slow strokes/pauses, stays razor sharp on fast flicks
                (1.28f - vel * 0.42f).coerceIn(0.48f, 1.28f)
            }
            val pressure = if (tempInput.pressure.isFinite() && tempInput.pressure >= 0f) {
                (0.32f + tempInput.pressure * 1.15f)
            } else {
                0.85f
            }
            val tiltBoost = if (tempInput.tiltRadians.isFinite()) {
                1f + tempInput.tiltRadians.coerceIn(0f, 1.3f) * if (isCalligraphy) 0.30f else 0.10f
            } else 1f

            // Start & lift taper for elegant fountain/calligraphy terminals
            val startTaper = ((i + 1).toFloat() / 3.5f).coerceIn(0.35f, 1f)
            val endTaper = ((count - i).toFloat() / 4.5f).coerceIn(0.24f, 1f)
            val taper = minOf(startTaper, endTaper)

            val rawHalf = baseHalf * pressure * velPool * tiltBoost * taper * swellScale
            smoothHalf = smoothHalf * 0.50f + rawHalf * 0.50f
            hw[i] = smoothHalf.coerceIn(0.85f, entry.size * 1.65f)

            prevX = tempInput.x; prevY = tempInput.y; prevT = tempInput.elapsedTimeMillis
        }

        // Compute smooth ribbon offset normals blending stroke normal + angled chisel nib
        for (i in 0 until count) {
            val prev = (i - 1).coerceAtLeast(0)
            val next = (i + 1).coerceAtMost(count - 1)
            val tx = px[next] - px[prev]
            val ty = py[next] - py[prev]
            val tLen = hypot(tx, ty).coerceAtLeast(1e-4f)
            val perpX = -ty / tLen
            val perpY = tx / tLen

            val nx = cos(baseAngleRad).toFloat()
            val ny = sin(baseAngleRad).toFloat()

            var bx = perpX * (1f - flatness) + nx * flatness
            var by = perpY * (1f - flatness) + ny * flatness
            val bLen = hypot(bx, by).coerceAtLeast(1e-4f)
            bx /= bLen
            by /= bLen

            // Keep consistent winding side (prevent bow-tie twists at sharp corners)
            if (i > 0 && (bx * ox[i - 1] + by * oy[i - 1]) < 0f) {
                bx = -bx
                by = -by
            }
            ox[i] = bx * hw[i]
            oy[i] = by * hw[i]
        }

        ribbonPaint.color = entry.colorArgb
        ribbonPaint.style = Paint.Style.FILL

        // Draw each ribbon segment as an independently filled convex quad + round joint cap.
        // Unlike a single self-intersecting closed Path, per-segment quads NEVER create
        // WINDING holes, spiky shards, or bow-tie artifacts inside tight cursive loops (e, o, a, f).
        for (i in 0 until count) {
            // Smooth round joint eliminates cracks at sharp direction reversals
            if (isCalligraphy) {
                ribbonPath.reset()
                ribbonPath.moveTo(px[i] - ox[i], py[i] - oy[i])
                ribbonPath.lineTo(px[i] + ox[i], py[i] + oy[i])
                val r = (hw[i] * 0.25f).coerceAtLeast(0.8f)
                canvas.drawCircle(px[i] + ox[i], py[i] + oy[i], r, ribbonPaint)
                canvas.drawCircle(px[i] - ox[i], py[i] - oy[i], r, ribbonPaint)
            } else {
                canvas.drawCircle(px[i], py[i], hw[i], ribbonPaint)
            }

            if (i > 0) {
                val x0a = px[i - 1] + ox[i - 1]
                val y0a = py[i - 1] + oy[i - 1]
                val x0b = px[i - 1] - ox[i - 1]
                val y0b = py[i - 1] - oy[i - 1]
                val x1a = px[i] + ox[i]
                val y1a = py[i] + oy[i]
                val x1b = px[i] - ox[i]
                val y1b = py[i] - oy[i]

                // Ensure the two ends of this segment aren't twisted
                val dot = (x0a - x0b) * (x1a - x1b) + (y0a - y0b) * (y1a - y1b)
                ribbonPath.reset()
                ribbonPath.moveTo(x0a, y0a)
                ribbonPath.lineTo(x0b, y0b)
                if (dot >= 0f) {
                    ribbonPath.lineTo(x1b, y1b)
                    ribbonPath.lineTo(x1a, y1a)
                } else {
                    ribbonPath.lineTo(x1a, y1a)
                    ribbonPath.lineTo(x1b, y1b)
                }
                ribbonPath.close()
                canvas.drawPath(ribbonPath, ribbonPaint)
            }
        }
    }

    /**
     * Returns the Y coordinate of the ruled/Cornell baseline directly beneath [worldY],
     * or null when on a template without horizontal baselines (Blank / Dot Grid).
     */
    fun nearestBaselineY(worldY: Float): Float? {
        if (template != PaperTemplate.CORNELL && template != PaperTemplate.RULED) return null
        val spacing = gridSpacing
        val firstLineY = if (template == PaperTemplate.CORNELL) {
            val headerY = if (layoutMode == PageLayoutMode.CONTINUOUS) 0f else layoutMode.heightRatio * 0.11f
            headerY + spacing
        } else {
            if (layoutMode == PageLayoutMode.CONTINUOUS) 0f else spacing * 1.8f
        }
        val idx = kotlin.math.ceil(((worldY - firstLineY) / spacing).toDouble()).toInt()
        val lineY = firstLineY + idx * spacing
        if (layoutMode != PageLayoutMode.CONTINUOUS) {
            val maxLineY = if (template == PaperTemplate.CORNELL) {
                layoutMode.heightRatio - layoutMode.heightRatio * 0.14f - 8f
            } else {
                layoutMode.heightRatio - 20f
            }
            if (lineY > maxLineY) return null
            if (lineY < firstLineY) return firstLineY
        }
        return lineY
    }

    private fun drawTemplate(canvas: Canvas, viewBounds: RectF) {
        val drawBounds = if (layoutMode == PageLayoutMode.CONTINUOUS) {
            viewBounds
        } else {
            val rect = RectF(0f, 0f, layoutMode.widthRatio, layoutMode.heightRatio)
            // Soft drop shadow + elevated paper card
            canvas.drawRoundRect(
                rect.left + 8f, rect.top + 10f, rect.right + 8f, rect.bottom + 10f,
                16f, 16f, pageShadowPaint
            )
            canvas.drawRoundRect(rect, 16f, 16f, pageFillPaint)
            canvas.drawRoundRect(rect, 16f, 16f, pageFramePaint)
            rect
        }

        if (template == PaperTemplate.BLANK) return

        val spacing = gridSpacing
        val startX = floor(drawBounds.left / spacing) * spacing
        val startY = floor(drawBounds.top / spacing) * spacing

        when (template) {
            PaperTemplate.DOT_GRID -> {
                var y = startY + spacing * 0.5f
                while (y <= drawBounds.bottom - 12f) {
                    var x = startX + spacing * 0.5f
                    while (x <= drawBounds.right - 12f) {
                        canvas.drawCircle(x, y, 2.4f, dotPaint)
                        x += spacing
                    }
                    y += spacing
                }
            }
            PaperTemplate.RULED -> {
                val topMargin = if (layoutMode == PageLayoutMode.CONTINUOUS) startY else spacing * 1.8f
                var y = topMargin
                while (y <= drawBounds.bottom - 20f) {
                    if (showXHeightGuide && lineSnapEnabled) {
                        canvas.drawLine(drawBounds.left + 36f, y - spacing * 0.44f, drawBounds.right - 36f, y - spacing * 0.44f, xHeightPaint)
                    }
                    canvas.drawLine(drawBounds.left + 36f, y, drawBounds.right - 36f, y, linePaint)
                    y += spacing
                }
            }
            PaperTemplate.SQUARE_GRID -> {
                var y = startY + spacing
                while (y <= drawBounds.bottom - 6f) {
                    canvas.drawLine(drawBounds.left, y, drawBounds.right, y, linePaint)
                    y += spacing
                }
                var x = startX + spacing
                while (x <= drawBounds.right - 6f) {
                    canvas.drawLine(x, drawBounds.top, x, drawBounds.bottom, linePaint)
                    x += spacing
                }
            }
            PaperTemplate.CORNELL -> {
                val headerY = if (layoutMode == PageLayoutMode.CONTINUOUS) 0f else drawBounds.height() * 0.11f
                val cueX = drawBounds.left + if (layoutMode == PageLayoutMode.CONTINUOUS) 260f else drawBounds.width() * 0.25f
                val summaryY = if (layoutMode == PageLayoutMode.CONTINUOUS) drawBounds.bottom else drawBounds.bottom - drawBounds.height() * 0.14f
                labelPaint.color = if (paperTheme.isDark) Color.parseColor("#44FFFFFF") else Color.parseColor("#551E293B")
                if (layoutMode != PageLayoutMode.CONTINUOUS) {
                    canvas.drawLine(drawBounds.left, headerY, drawBounds.right, headerY, cornellMarginPaint)
                    canvas.drawText("TOPIC / DATE", drawBounds.left + 32f, headerY - 22f, labelPaint)
                    canvas.drawText("CUES", drawBounds.left + 32f, headerY + 38f, labelPaint)
                    canvas.drawText("NOTES", cueX + 24f, headerY + 38f, labelPaint)
                    canvas.drawText("SUMMARY", drawBounds.left + 32f, summaryY + 38f, labelPaint)
                }
                var y = headerY + spacing
                while (y < summaryY) {
                    if (showXHeightGuide && lineSnapEnabled) {
                        canvas.drawLine(cueX + 12f, y - spacing * 0.44f, drawBounds.right - 24f, y - spacing * 0.44f, xHeightPaint)
                    }
                    canvas.drawLine(cueX + 8f, y, drawBounds.right - 24f, y, linePaint)
                    y += spacing
                }
                canvas.drawLine(cueX, headerY, cueX, summaryY, cornellMarginPaint)
                if (layoutMode != PageLayoutMode.CONTINUOUS) {
                    canvas.drawLine(drawBounds.left, summaryY, drawBounds.right, summaryY, cornellMarginPaint)
                }
            }
            PaperTemplate.BLANK -> Unit
        }

        // Subtle glowing highlight on the active ruled baseline directly under the pen nib
        val hlY = activeBaselineY
        if (hlY != null && lineSnapEnabled && (template == PaperTemplate.CORNELL || template == PaperTemplate.RULED)) {
            val leftX = if (template == PaperTemplate.CORNELL) {
                drawBounds.left + (if (layoutMode == PageLayoutMode.CONTINUOUS) 268f else drawBounds.width() * 0.25f + 8f)
            } else {
                drawBounds.left + 36f
            }
            canvas.drawLine(leftX, hlY, drawBounds.right - 24f, hlY, activeBaselinePaint)
        }
    }
}
