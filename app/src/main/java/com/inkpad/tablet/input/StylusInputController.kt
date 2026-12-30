package com.inkpad.tablet.input

import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import com.inkpad.tablet.audio.StylusAudioEngine
import com.inkpad.tablet.data.BrushKind
import com.inkpad.tablet.data.PenConfig
import com.inkpad.tablet.ink.BrushFactory
import com.inkpad.tablet.ink.DryInkCanvasView
import com.inkpad.tablet.ink.ShapeSnapper
import com.inkpad.tablet.ink.SpatialStrokeIndex
import kotlin.math.hypot

enum class ActiveTool {
    BALLPOINT,
    FOUNTAIN,
    CALLIGRAPHY,
    HIGHLIGHTER,
    ERASER,
    LASSO
}

enum class EraserMode {
    WHOLE_STROKE,
    SEGMENT
}

data class StrokeCommitEvent(
    val stroke: Stroke,
    val brushKind: BrushKind,
    val colorArgb: Int,
    val nibAngleDeg: Float,
    val flatness: Float = 0.4f,
    val inkSwell: Float = 0.7f,
    val tipTaper: Boolean = true
)

data class SegmentEraseResult(
    val removedIds: List<String>,
    val removedEntries: List<SpatialStrokeIndex.Entry>,
    val replacementStrokes: List<StrokeCommitEvent>
)

/**
 * Full Moto Pen Pro + Multi-touch input controller:
 * - Strict palm rejection (300ms cooldown after pen lift)
 * - Single-finger pan & pinch-zoom only when stylus is idle
 * - Two-finger tap = Undo, Three-finger tap = Redo
 * - Live hover cursor ring matching exact nib width & color
 * - Barrel button (BUTTON_STYLUS_PRIMARY) = hold-to-erase or hold-to-lasso
 * - Whole-stroke vs Segment/pixel eraser
 * - Polygon lasso hit-testing
 * - Hold-to-snap (~350ms) geometric shapes (line, arrow, rectangle, circle)
 * - MotionEventPredictor + synchronous wet-to-dry handoff (zero 1-frame flicker)
 */
class StylusInputController(
    private val touchTarget: View,
    private val dryCanvas: DryInkCanvasView,
    private val wetInkView: InProgressStrokesView,
    private val onStrokeCommitted: (StrokeCommitEvent) -> Unit,
    private val onWholeStrokesErased: (List<SpatialStrokeIndex.Entry>) -> Unit,
    private val onSegmentErased: (SegmentEraseResult) -> Unit,
    private val onLassoSelected: (List<SpatialStrokeIndex.Entry>, RectF) -> Unit,
    private val onUndoGesture: () -> Unit,
    private val onRedoGesture: () -> Unit,
    private val audioEngine: StylusAudioEngine? = null,
    private val onCanvasInteract: () -> Unit = {}
) : View.OnTouchListener, View.OnHoverListener, InProgressStrokesFinishedListener {

    companion object {
        private const val PALM_REJECTION_COOLDOWN_MS = 300L
        private const val ERASER_RADIUS_SCREEN_PX = 24f
        private const val SHAPE_SNAP_HOLD_MS = 550L
        private const val SHAPE_SNAP_MOVE_SLOP_PX = 8f
        private const val TAP_MAX_DURATION_MS = 280L
        private const val TAP_MAX_MOVE_PX = 28f
    }

    var activeTool: ActiveTool = ActiveTool.BALLPOINT
    var eraserMode: EraserMode = EraserMode.WHOLE_STROKE
    var barrelButtonTool: ActiveTool = ActiveTool.ERASER
    var activeColorArgb: Int = 0xFFF4F4F5.toInt()
    var activeBrushSize: Float = 7.5f
    var calligraphyNibAngleDeg: Float = 35f
    var activePenConfig: PenConfig = PenConfig.defaultFor(BrushKind.FOUNTAIN)

    private val predictor = MotionEventPredictor.newInstance(touchTarget)
    private val pointerToStrokeId = HashMap<Int, InProgressStrokeId>()
    private val strokeIdToMeta = HashMap<InProgressStrokeId, StrokeCommitEventMeta>()

    private data class StrokeCommitEventMeta(
        val kind: BrushKind,
        val colorArgb: Int,
        val nibAngleDeg: Float,
        val flatness: Float,
        val inkSwell: Float,
        val tipTaper: Boolean
    )

    // Strict palm rejection state
    private var lastStylusTimeMs = 0L
    private var stylusDown = false

    // Hold-to-snap state
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeStrokeWorldPoints = ArrayList<PointF>()
    private var lastStylusScreenX = 0f
    private var lastStylusScreenY = 0f
    private var lastAudioMoveX = 0f
    private var lastAudioMoveY = 0f
    private var lastAudioMoveMs = 0L
    private var snappedStrokePending: Stroke? = null
    private var activeStylusPointerId = -1
    private val shapeSnapRunnable = Runnable {
        if (!stylusDown) return@Runnable
        val kind = currentBrushKind()
        if (kind == BrushKind.HIGHLIGHTER) return@Runnable
        val snapped = ShapeSnapper.trySnap(
            rawPoints = activeStrokeWorldPoints,
            brushKind = kind,
            colorArgb = activeColorArgb,
            brushSize = activeBrushSize
        )
        if (snapped != null) {
            snappedStrokePending = snapped
            touchTarget.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            audioEngine?.playSnapLock()
        }
    }

    // World <-> Screen transform
    private val transformMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val matrixValues = FloatArray(9)

    // Pan/zoom + multi-finger tap detection
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var isPanning = false
    private var fingerGestureStartMs = 0L
    private var fingerMaxCount = 0
    private var fingerMoved = false
    private var fingerDownX = 0f
    private var fingerDownY = 0f

    // Polygon lasso tracking
    private val lassoPointsWorld = ArrayList<PointF>()
    private var lassoActive = false

    // Eraser batching per gesture
    private val erasedWholeInGesture = LinkedHashMap<String, SpatialStrokeIndex.Entry>()
    private val segmentRemovedIds = LinkedHashSet<String>()
    private val segmentRemovedOriginals = LinkedHashMap<String, SpatialStrokeIndex.Entry>()
    private val segmentReplacements = ArrayList<StrokeCommitEvent>()

    private val scaleDetector = ScaleGestureDetector(
        touchTarget.context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (stylusDown || isWithinPalmCooldown()) return false
                fingerMoved = true
                val currentScale = currentScaleFactor()
                val targetScale = (currentScale * detector.scaleFactor).coerceIn(0.25f, 8.0f)
                val applied = targetScale / currentScale
                transformMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
                applyTransform()
                return true
            }
        }
    )

    init {
        touchTarget.setOnTouchListener(this)
        touchTarget.setOnHoverListener(this)
        wetInkView.addFinishedStrokesListener(this)
        dryCanvas.setTransform(transformMatrix)
    }

    fun release() {
        mainHandler.removeCallbacks(shapeSnapRunnable)
        wetInkView.removeFinishedStrokesListener(this)
    }

    fun currentBrushKind(): BrushKind = when (activeTool) {
        ActiveTool.FOUNTAIN -> BrushKind.FOUNTAIN
        ActiveTool.CALLIGRAPHY -> BrushKind.CALLIGRAPHY
        ActiveTool.HIGHLIGHTER -> BrushKind.HIGHLIGHTER
        else -> BrushKind.BALLPOINT
    }

    fun currentEffectiveColor(): Int =
        BrushFactory.effectiveColor(currentBrushKind(), activeColorArgb)

    fun resetView() {
        transformMatrix.reset()
        applyTransform()
    }

    /**
     * Fits a discrete page (A4 / Letter / 16:10 / PDF) cleanly between the slim top bar
     * and bottom floating dock, centered horizontally with zero dead black gap at the top.
     */
    fun centerPageInViewport(worldWidth: Float, worldHeight: Float) {
        val vw = dryCanvas.width.toFloat()
        val vh = dryCanvas.height.toFloat()
        if (vw <= 1f || vh <= 1f || worldWidth <= 1f || worldHeight <= 1f) {
            dryCanvas.post { centerPageInViewport(worldWidth, worldHeight) }
            return
        }
        val density = dryCanvas.resources.displayMetrics.density
        val topClear = 68f * density
        val bottomClear = 88f * density
        val sidePad = 48f * density
        val availW = (vw - sidePad * 2f).coerceAtLeast(100f)
        val availH = (vh - topClear - bottomClear).coerceAtLeast(100f)
        val scale = minOf(availW / worldWidth, availH / worldHeight).coerceIn(0.45f, 2.2f)
        val tx = (vw - worldWidth * scale) * 0.5f
        val ty = topClear + (availH - worldHeight * scale) * 0.5f
        transformMatrix.reset()
        transformMatrix.postScale(scale, scale)
        transformMatrix.postTranslate(tx, ty)
        applyTransform()
    }

    fun applyTransform() {
        transformMatrix.invert(inverseMatrix)
        dryCanvas.setTransform(transformMatrix)
        // touchOverlay and wetInkView share the exact same screen bounds, so
        // motionEventToViewTransform MUST remain identity. Wet ink maps world->view
        // automatically via inverse(motionEventToWorldTransform).
        wetInkView.motionEventToViewTransform = Matrix()
    }

    private fun currentScaleFactor(): Float {
        transformMatrix.getValues(matrixValues)
        return matrixValues[Matrix.MSCALE_X].coerceAtLeast(0.05f)
    }

    private fun isWithinPalmCooldown(): Boolean =
        (SystemClock.uptimeMillis() - lastStylusTimeMs) < PALM_REJECTION_COOLDOWN_MS

    private fun isStylusEvent(event: MotionEvent, pointerIndex: Int = event.actionIndex): Boolean {
        val type = event.getToolType(pointerIndex)
        return type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
    }

    private fun effectiveToolForStylus(event: MotionEvent, pointerIndex: Int): ActiveTool {
        if (event.getToolType(pointerIndex) == MotionEvent.TOOL_TYPE_ERASER) {
            return ActiveTool.ERASER
        }
        val barrelPressed = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        return if (barrelPressed) barrelButtonTool else activeTool
    }

    override fun onHover(v: View, event: MotionEvent): Boolean {
        if (!isStylusEvent(event, 0)) return false
        lastStylusTimeMs = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                val tool = effectiveToolForStylus(event, 0)
                val isEraser = tool == ActiveTool.ERASER
                val effectiveSize = if (currentBrushKind() == BrushKind.HIGHLIGHTER) {
                    (activeBrushSize * 3.0f).coerceAtLeast(18f)
                } else {
                    activeBrushSize
                }
                val radiusPx = if (isEraser) {
                    ERASER_RADIUS_SCREEN_PX
                } else {
                    (effectiveSize * 0.5f * currentScaleFactor()).coerceAtLeast(3.5f)
                }
                val (_, wy) = dryCanvas.screenToWorld(event.x, event.y)
                dryCanvas.activeBaselineY = if (dryCanvas.lineSnapEnabled) dryCanvas.nearestBaselineY(wy) else null
                dryCanvas.updateHoverCursor(
                    visible = true,
                    screenX = event.x,
                    screenY = event.y,
                    radiusPx = radiusPx,
                    colorArgb = currentEffectiveColor(),
                    isEraser = isEraser
                )
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                dryCanvas.activeBaselineY = null
                dryCanvas.updateHoverCursor(visible = false)
            }
        }
        return true
    }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            onCanvasInteract()
        }
        val stylus = isStylusEvent(event, event.actionIndex)
        if (stylus) {
            lastStylusTimeMs = SystemClock.uptimeMillis()
            return handleStylusTouch(event)
        }
        // Strict palm rejection whenever stylus is active or within 300ms cooldown
        if (stylusDown || isWithinPalmCooldown()) return true
        return handleFingerInput(event)
    }

    private fun handleStylusTouch(event: MotionEvent): Boolean {
        dryCanvas.updateHoverCursor(visible = false)
        predictor.record(event)

        val actionIndex = event.actionIndex
        val pointerId = event.getPointerId(actionIndex)
        val barrelPressed = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        val tool = effectiveToolForStylus(event, actionIndex)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                stylusDown = true
                isPanning = false
                activeStylusPointerId = pointerId
                snappedStrokePending = null
                activeStrokeWorldPoints.clear()
                lastStylusScreenX = event.getX(actionIndex)
                lastStylusScreenY = event.getY(actionIndex)
                lastAudioMoveX = lastStylusScreenX
                lastAudioMoveY = lastStylusScreenY
                lastAudioMoveMs = event.eventTime

                when (tool) {
                    ActiveTool.ERASER -> {
                        erasedWholeInGesture.clear()
                        segmentRemovedIds.clear()
                        segmentRemovedOriginals.clear()
                        segmentReplacements.clear()
                        performEraseAt(event.getX(actionIndex), event.getY(actionIndex), forceWhole = barrelPressed)
                    }
                    ActiveTool.LASSO -> {
                        lassoPointsWorld.clear()
                        val (wx, wy) = dryCanvas.screenToWorld(event.getX(actionIndex), event.getY(actionIndex))
                        lassoPointsWorld.add(PointF(wx, wy))
                        lassoActive = true
                        dryCanvas.selectionWorldRect = null
                        dryCanvas.lassoPolygonWorld = lassoPointsWorld.toList()
                    }
                    else -> {
                        val kind = currentBrushKind()
                        val cfg = activePenConfig
                        val color = cfg.effectiveColorArgb()
                        val brush = BrushFactory.createBrush(kind, cfg)
                        val strokeId = wetInkView.startStroke(
                            event = event,
                            pointerId = pointerId,
                            brush = brush,
                            motionEventToWorldTransform = Matrix(inverseMatrix),
                            strokeToWorldTransform = Matrix()
                        )
                        pointerToStrokeId[pointerId] = strokeId
                        strokeIdToMeta[strokeId] = StrokeCommitEventMeta(
                            kind = kind,
                            colorArgb = color,
                            nibAngleDeg = cfg.nibAngleDeg,
                            flatness = cfg.nibFlatness,
                            inkSwell = cfg.inkFlowSwell,
                            tipTaper = cfg.tipTaper
                        )

                        val (wx, wy) = dryCanvas.screenToWorld(event.getX(actionIndex), event.getY(actionIndex))
                        activeStrokeWorldPoints.add(PointF(wx, wy))
                        scheduleShapeSnapTimer()
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (tool) {
                    ActiveTool.ERASER -> {
                        for (h in 0 until event.historySize) {
                            performEraseAt(event.getHistoricalX(0, h), event.getHistoricalY(0, h), forceWhole = barrelPressed)
                        }
                        performEraseAt(event.getX(0), event.getY(0), forceWhole = barrelPressed)
                    }
                    ActiveTool.LASSO -> {
                        if (lassoActive) {
                            val (wx, wy) = dryCanvas.screenToWorld(event.x, event.y)
                            lassoPointsWorld.add(PointF(wx, wy))
                            dryCanvas.lassoPolygonWorld = lassoPointsWorld.toList()
                        }
                    }
                    else -> {
                        val predicted = predictor.predict()
                        try {
                            for (i in 0 until event.pointerCount) {
                                val pid = event.getPointerId(i)
                                val sid = pointerToStrokeId[pid] ?: continue
                                wetInkView.addToStroke(event, pid, sid, predicted)
                                val (wx, wy) = dryCanvas.screenToWorld(event.getX(i), event.getY(i))
                                activeStrokeWorldPoints.add(PointF(wx, wy))

                                // Strictly motion-gated, click-free audio feedback
                                val dtMs = (event.eventTime - lastAudioMoveMs).coerceAtLeast(1L).toFloat()
                                val stepDist = hypot(event.getX(i) - lastAudioMoveX, event.getY(i) - lastAudioMoveY)
                                if (stepDist < 1.2f) {
                                    audioEngine?.fadeToSilence()
                                } else {
                                    val vel = stepDist / dtMs
                                    audioEngine?.startOrUpdateNib(currentBrushKind(), vel, event.getPressure(i))
                                    lastAudioMoveX = event.getX(i)
                                    lastAudioMoveY = event.getY(i)
                                    lastAudioMoveMs = event.eventTime
                                }

                                val moveDist = hypot(event.getX(i) - lastStylusScreenX, event.getY(i) - lastStylusScreenY)
                                if (moveDist > SHAPE_SNAP_MOVE_SLOP_PX) {
                                    lastStylusScreenX = event.getX(i)
                                    lastStylusScreenY = event.getY(i)
                                    snappedStrokePending = null
                                    scheduleShapeSnapTimer()
                                }
                            }
                        } finally {
                            predicted?.recycle()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                mainHandler.removeCallbacks(shapeSnapRunnable)
                audioEngine?.stopNibLoop()
                stylusDown = false
                lastStylusTimeMs = SystemClock.uptimeMillis()

                when (tool) {
                    ActiveTool.ERASER -> {
                        if (erasedWholeInGesture.isNotEmpty()) {
                            onWholeStrokesErased(erasedWholeInGesture.values.toList())
                            erasedWholeInGesture.clear()
                        }
                        if (segmentRemovedIds.isNotEmpty()) {
                            onSegmentErased(
                                SegmentEraseResult(
                                    removedIds = segmentRemovedIds.toList(),
                                    removedEntries = segmentRemovedOriginals.values.toList(),
                                    replacementStrokes = segmentReplacements.toList()
                                )
                            )
                            segmentRemovedIds.clear()
                            segmentRemovedOriginals.clear()
                            segmentReplacements.clear()
                        }
                    }
                    ActiveTool.LASSO -> {
                        lassoActive = false
                        val poly = lassoPointsWorld.toList()
                        dryCanvas.lassoPolygonWorld = emptyList()
                        if (poly.size >= 3) {
                            val selected = dryCanvas.strokeIndex.hitTestPolygon(poly)
                            if (selected.isNotEmpty()) {
                                var minX = Float.POSITIVE_INFINITY
                                var minY = Float.POSITIVE_INFINITY
                                var maxX = Float.NEGATIVE_INFINITY
                                var maxY = Float.NEGATIVE_INFINITY
                                for (e in selected) {
                                    minX = minOf(minX, e.bounds.left)
                                    minY = minOf(minY, e.bounds.top)
                                    maxX = maxOf(maxX, e.bounds.right)
                                    maxY = maxOf(maxY, e.bounds.bottom)
                                }
                                val bounds = RectF(minX, minY, maxX, maxY)
                                dryCanvas.selectionWorldRect = bounds
                                onLassoSelected(selected, bounds)
                            }
                        }
                        lassoPointsWorld.clear()
                    }
                    else -> {
                        val sid = pointerToStrokeId.remove(pointerId)
                        val snapped = snappedStrokePending
                        snappedStrokePending = null
                        if (snapped != null && sid != null) {
                            val meta = strokeIdToMeta.remove(sid)
                            wetInkView.cancelStroke(sid, event)
                            val kind = meta?.kind ?: currentBrushKind()
                            val color = meta?.colorArgb ?: activeColorArgb
                            val angle = meta?.nibAngleDeg ?: calligraphyNibAngleDeg
                            onStrokeCommitted(
                                StrokeCommitEvent(
                                    snapped, kind, color, angle,
                                    flatness = meta?.flatness ?: activePenConfig.nibFlatness,
                                    inkSwell = 0f,
                                    tipTaper = false
                                )
                            )
                            dryCanvas.invalidate()
                        } else if (sid != null) {
                            wetInkView.finishStroke(event, pointerId, sid)
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(shapeSnapRunnable)
                audioEngine?.stopNibLoop()
                stylusDown = false
                lassoActive = false
                snappedStrokePending = null
                dryCanvas.lassoPolygonWorld = emptyList()
                val sid = pointerToStrokeId.remove(pointerId)
                if (sid != null) {
                    strokeIdToMeta.remove(sid)
                    wetInkView.cancelStroke(sid, event)
                }
                return true
            }
        }
        return true
    }

    private fun scheduleShapeSnapTimer() {
        mainHandler.removeCallbacks(shapeSnapRunnable)
        mainHandler.postDelayed(shapeSnapRunnable, SHAPE_SNAP_HOLD_MS)
    }

    private fun handleFingerInput(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerGestureStartMs = SystemClock.uptimeMillis()
                fingerMaxCount = 1
                fingerMoved = false
                fingerDownX = event.x
                fingerDownY = event.y
                lastPanX = event.x
                lastPanY = event.y
                isPanning = true
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                fingerMaxCount = maxOf(fingerMaxCount, event.pointerCount)
                isPanning = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot(event.x - fingerDownX, event.y - fingerDownY)
                if (dist > TAP_MAX_MOVE_PX) fingerMoved = true
                if (isPanning && event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastPanX
                    val dy = event.y - lastPanY
                    transformMatrix.postTranslate(dx, dy)
                    lastPanX = event.x
                    lastPanY = event.y
                    applyTransform()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                isPanning = false
                val elapsed = SystemClock.uptimeMillis() - fingerGestureStartMs
                if (!fingerMoved && elapsed <= TAP_MAX_DURATION_MS) {
                    when (fingerMaxCount) {
                        2 -> onUndoGesture()
                        3 -> onRedoGesture()
                    }
                }
                fingerMaxCount = 0
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPanning = false
                fingerMaxCount = 0
                return true
            }
        }
        return true
    }

    private fun performEraseAt(screenX: Float, screenY: Float, forceWhole: Boolean) {
        val (wx, wy) = dryCanvas.screenToWorld(screenX, screenY)
        val worldRadius = ERASER_RADIUS_SCREEN_PX / currentScaleFactor()
        val hits = dryCanvas.strokeIndex.hitTestCircle(wx, wy, worldRadius)
        if (hits.isEmpty()) return

        if (forceWhole || eraserMode == EraserMode.WHOLE_STROKE) {
            for (entry in hits) {
                dryCanvas.strokeIndex.remove(entry.id)
                erasedWholeInGesture[entry.id] = entry
            }
            dryCanvas.invalidate()
        } else {
            // Segment / pixel eraser splits strokes around the eraser circle
            for (entry in hits) {
                val split = com.inkpad.tablet.ink.StrokeSerializer.eraseSegments(
                    entry.stroke,
                    wx,
                    wy,
                    worldRadius
                ) ?: continue
                dryCanvas.strokeIndex.remove(entry.id)
                segmentRemovedIds.add(entry.id)
                segmentRemovedOriginals.putIfAbsent(entry.id, entry)
                for (sub in split) {
                    segmentReplacements.add(
                        StrokeCommitEvent(
                            stroke = sub,
                            brushKind = entry.brushKind,
                            colorArgb = entry.baseColorArgb,
                            nibAngleDeg = entry.nibAngleDeg
                        )
                    )
                    // Draw immediately on dry layer
                    dryCanvas.strokeIndex.add(
                        id = java.util.UUID.randomUUID().toString(),
                        stroke = sub,
                        brushKind = entry.brushKind,
                        colorArgb = entry.colorArgb,
                        baseColorArgb = entry.baseColorArgb,
                        nibAngleDeg = entry.nibAngleDeg
                    )
                }
            }
            dryCanvas.invalidate()
        }
    }

    /**
     * Synchronous Wet-to-Dry handoff on the UI thread to prevent any 1-frame blink.
     * When Line Snap is enabled on Cornell / Ruled paper, gently seats non-highlighter
     * strokes cleanly touching the nearest horizontal baseline (keeping descenders natural).
     */
    override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
        if (strokes.isEmpty()) return
        for ((strokeId, rawStroke) in strokes) {
            val meta = strokeIdToMeta.remove(strokeId)
            val kind = meta?.kind ?: currentBrushKind()
            val color = meta?.colorArgb ?: activeColorArgb
            val angle = meta?.nibAngleDeg ?: calligraphyNibAngleDeg
            val finalStroke = if (dryCanvas.lineSnapEnabled && kind != BrushKind.HIGHLIGHTER) {
                snapStrokeToBaseline(rawStroke, kind, color, angle)
            } else {
                rawStroke
            }
            onStrokeCommitted(
                StrokeCommitEvent(
                    finalStroke, kind, color, angle,
                    flatness = meta?.flatness ?: activePenConfig.nibFlatness,
                    inkSwell = meta?.inkSwell ?: activePenConfig.inkFlowSwell,
                    tipTaper = meta?.tipTaper ?: activePenConfig.tipTaper
                )
            )
        }
        dryCanvas.invalidate()
        wetInkView.removeFinishedStrokes(strokes.keys)
    }

    private fun snapStrokeToBaseline(
        stroke: Stroke,
        kind: BrushKind,
        colorArgb: Int,
        nibAngleDeg: Float
    ): Stroke {
        val box = stroke.shape.computeBoundingBox() ?: return stroke
        val targetBaselineY = dryCanvas.nearestBaselineY(box.yMax) ?: return stroke
        // Seat the stroke bottom touching the top edge of the ruled line
        val halfStroke = (stroke.brush.size * 0.35f).coerceAtLeast(1f)
        val desiredMaxY = targetBaselineY - halfStroke
        val deltaY = desiredMaxY - box.yMax
        // Only snap when reasonably close (within 42% of line spacing) so intentional
        // ascenders/punctuation/descenders aren't ripped to another line!
        val maxShift = dryCanvas.gridSpacing * 0.42f
        if (kotlin.math.abs(deltaY) < 1.2f || kotlin.math.abs(deltaY) > maxShift) return stroke
        return com.inkpad.tablet.ink.StrokeSerializer.transformStroke(
            source = stroke,
            tx = 0f,
            ty = deltaY,
            scale = 1f,
            pivotX = 0f,
            pivotY = 0f,
            brushKind = kind,
            colorArgb = colorArgb,
            nibAngleDeg = nibAngleDeg
        )
    }
}
