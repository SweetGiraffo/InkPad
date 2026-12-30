package com.inkpad.tablet.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.inkpad.tablet.InkPadApp
import com.inkpad.tablet.R
import com.inkpad.tablet.audio.StylusAudioEngine
import com.inkpad.tablet.data.BrushKind
import com.inkpad.tablet.data.NotebookEntity
import com.inkpad.tablet.data.PageEntity
import com.inkpad.tablet.data.PageLayoutMode
import com.inkpad.tablet.data.PaperTemplate
import com.inkpad.tablet.data.PaperTheme
import com.inkpad.tablet.data.PenConfig
import com.inkpad.tablet.data.StrokeEntity
import com.inkpad.tablet.databinding.ActivityMainBinding
import com.inkpad.tablet.ink.BrushFactory
import com.inkpad.tablet.ink.SpatialStrokeIndex
import com.inkpad.tablet.ink.StrokeSerializer
import com.inkpad.tablet.ink.TemplatePreview
import com.inkpad.tablet.input.ActiveTool
import com.inkpad.tablet.input.DisplayRefreshController
import com.inkpad.tablet.input.EraserMode
import com.inkpad.tablet.input.SegmentEraseResult
import com.inkpad.tablet.input.StrokeCommitEvent
import com.inkpad.tablet.input.StylusInputController
import com.inkpad.tablet.pdf.PdfAnnotationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NOTEBOOK_ID = "notebook_id"
        private const val AUTOSAVE_DEBOUNCE_MS = 1200L
        private const val PREFS_STUDIO = "inkpad_studio_prefs"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var inputController: StylusInputController
    private lateinit var pdfManager: PdfAnnotationManager
    private lateinit var audioEngine: StylusAudioEngine

    private val db by lazy { (application as InkPadApp).database }
    private val prefs by lazy { getSharedPreferences(PREFS_STUDIO, Context.MODE_PRIVATE) }

    private var notebook: NotebookEntity? = null
    private var currentPage: PageEntity? = null
    private var pages: MutableList<PageEntity> = mutableListOf()
    private var currentPageIdx: Int = 0
    private var currentPdfBitmap: Bitmap? = null
    private var currentPdfBounds: RectF? = null

    // Remembered per-pen configuration (thickness, opacity, angle, flatness, pressure, ink swell)
    private val penConfigs = HashMap<BrushKind, PenConfig>()
    private val paletteColors = listOf(
        Color.parseColor("#F4F4F5"),
        Color.parseColor("#18181B"),
        Color.parseColor("#60A5FA"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#F87171"),
        Color.parseColor("#4ADE80"),
        Color.parseColor("#FBBF24"),
        Color.parseColor("#C084FC")
    )

    // Delta-based Undo/Redo stack per page
    private sealed class DeltaAction {
        data class AddStroke(val entities: List<StrokeEntity>) : DeltaAction()
        data class RemoveStroke(val entities: List<StrokeEntity>) : DeltaAction()
        data class TransformStrokes(
            val before: List<StrokeEntity>,
            val after: List<StrokeEntity>
        ) : DeltaAction()
    }

    private val undoByPage = HashMap<Long, ArrayDeque<DeltaAction>>()
    private val redoByPage = HashMap<Long, ArrayDeque<DeltaAction>>()
    private val entityCache = HashMap<String, StrokeEntity>()

    private val saveHandler = Handler(Looper.getMainLooper())
    private val pendingUpserts = LinkedHashMap<String, StrokeEntity>()
    private val pendingDeletes = LinkedHashSet<String>()
    private val flushRunnable = Runnable { flushPendingSaves() }

    private var suppressInspectorEvents = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        enableImmersiveCanvas()
        val lockedHz = DisplayRefreshController.lockMaxRefreshRate(this)
        binding.tvRefreshBadge.text = "${lockedHz.toInt()} Hz"

        loadPenConfigs()
        binding.dryCanvas.paperTheme = PaperTheme.fromId(prefs.getInt("paper_theme", PaperTheme.AMOLED.id))
        binding.dryCanvas.gridSpacing = prefs.getFloat("grid_spacing", 60f)
        binding.dryCanvas.lineSnapEnabled = prefs.getBoolean("line_snap", true)
        binding.dryCanvas.showXHeightGuide = prefs.getBoolean("xheight_guide", true)

        pdfManager = PdfAnnotationManager(this)
        audioEngine = StylusAudioEngine(this)

        inputController = StylusInputController(
            touchTarget = binding.touchOverlay,
            dryCanvas = binding.dryCanvas,
            wetInkView = binding.inProgressStrokesView,
            onStrokeCommitted = ::handleStrokeCommitted,
            onWholeStrokesErased = ::handleWholeStrokesErased,
            onSegmentErased = ::handleSegmentErased,
            onLassoSelected = ::handleLassoSelected,
            onUndoGesture = ::performUndo,
            onRedoGesture = ::performRedo,
            audioEngine = audioEngine,
            onCanvasInteract = ::dismissAllPopovers
        )

        setupToolbar()
        setupPenInspector()
        setupEraserInspector()
        setupDraggablePill()
        applyActivePenToController(BrushKind.FOUNTAIN)
        selectActiveVisualTool(ActiveTool.FOUNTAIN)
        loadNotebookFromIntent()
    }

    override fun onResume() {
        super.onResume()
        val lockedHz = DisplayRefreshController.lockMaxRefreshRate(this)
        binding.tvRefreshBadge.text = "${lockedHz.toInt()} Hz"
    }

    override fun onPause() {
        super.onPause()
        flushPendingSaves()
        saveCoverThumbnailIfPageOne()
    }

    override fun onDestroy() {
        super.onDestroy()
        saveHandler.removeCallbacks(flushRunnable)
        flushPendingSaves()
        inputController.release()
        audioEngine.release()
        pdfManager.close()
    }

    private fun enableImmersiveCanvas() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
    }

    private fun loadPenConfigs() {
        for (kind in BrushKind.entries) {
            val def = PenConfig.defaultFor(kind)
            val p = kind.key
            penConfigs[kind] = PenConfig(
                colorArgb = prefs.getInt("${p}_color", def.colorArgb),
                sizePx = prefs.getFloat("${p}_size", def.sizePx),
                opacity = prefs.getFloat("${p}_opacity", def.opacity),
                pressureSensitivity = prefs.getFloat("${p}_pressure", def.pressureSensitivity),
                nibAngleDeg = prefs.getFloat("${p}_angle", def.nibAngleDeg),
                nibFlatness = prefs.getFloat("${p}_flatness", def.nibFlatness),
                inkFlowSwell = prefs.getFloat("${p}_swell", def.inkFlowSwell),
                velocitySensitivity = prefs.getFloat("${p}_vel", def.velocitySensitivity),
                tipTaper = prefs.getBoolean("${p}_taper", def.tipTaper)
            )
        }
    }

    private fun savePenConfig(kind: BrushKind, cfg: PenConfig) {
        penConfigs[kind] = cfg
        val p = kind.key
        prefs.edit()
            .putInt("${p}_color", cfg.colorArgb)
            .putFloat("${p}_size", cfg.sizePx)
            .putFloat("${p}_opacity", cfg.opacity)
            .putFloat("${p}_pressure", cfg.pressureSensitivity)
            .putFloat("${p}_angle", cfg.nibAngleDeg)
            .putFloat("${p}_flatness", cfg.nibFlatness)
            .putFloat("${p}_swell", cfg.inkFlowSwell)
            .putFloat("${p}_vel", cfg.velocitySensitivity)
            .putBoolean("${p}_taper", cfg.tipTaper)
            .apply()
        updatePenUnderlines()
    }

    private fun applyActivePenToController(kind: BrushKind) {
        val cfg = penConfigs[kind] ?: PenConfig.defaultFor(kind)
        inputController.activePenConfig = cfg
        inputController.activeColorArgb = cfg.colorArgb
        inputController.activeBrushSize = cfg.sizePx
        inputController.calligraphyNibAngleDeg = cfg.nibAngleDeg
    }

    private fun updatePenUnderlines() {
        fun tintBar(v: View, color: Int) {
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 4f
                setColor(color or 0xFF000000.toInt())
            }
        }
        tintBar(binding.dotBallpoint, penConfigs[BrushKind.BALLPOINT]?.colorArgb ?: Color.WHITE)
        tintBar(binding.dotFountain, penConfigs[BrushKind.FOUNTAIN]?.colorArgb ?: Color.WHITE)
        tintBar(binding.dotCalligraphy, penConfigs[BrushKind.CALLIGRAPHY]?.colorArgb ?: Color.BLUE)
        tintBar(binding.dotHighlighter, penConfigs[BrushKind.HIGHLIGHTER]?.colorArgb ?: Color.YELLOW)
    }

    private fun dismissAllPopovers() {
        binding.penInspectorCard.visibility = View.GONE
        binding.eraserInspectorCard.visibility = View.GONE
    }

    private fun loadNotebookFromIntent() {
        val nbId = intent.getLongExtra(EXTRA_NOTEBOOK_ID, -1L)
        lifecycleScope.launch {
            val loadedNb = withContext(Dispatchers.IO) {
                if (nbId > 0L) db.notebookDao().getNotebook(nbId)
                else db.notebookDao().getAllNotebooks().firstOrNull()
            } ?: run {
                val newId = withContext(Dispatchers.IO) {
                    val id = db.notebookDao().insert(
                        NotebookEntity(
                            title = "Quick Note",
                            templateId = PaperTemplate.DOT_GRID.id,
                            layoutModeId = PageLayoutMode.A4.id
                        )
                    )
                    db.pageDao().insert(PageEntity(notebookId = id, pageIndex = 0))
                    id
                }
                withContext(Dispatchers.IO) { db.notebookDao().getNotebook(newId) }!!
            }
            notebook = loadedNb
            binding.tvNotebookTitle.text = loadedNb.title
            binding.dryCanvas.layoutMode = PageLayoutMode.fromId(loadedNb.layoutModeId)

            val loadedPages = withContext(Dispatchers.IO) {
                db.pageDao().getPagesForNotebook(loadedNb.id).toMutableList()
            }
            if (loadedPages.isEmpty()) {
                val p = PageEntity(
                    notebookId = loadedNb.id,
                    pageIndex = 0,
                    pdfPageIndex = if (loadedNb.pdfUri != null) 0 else -1,
                    templateId = loadedNb.templateId
                )
                val pid = withContext(Dispatchers.IO) { db.pageDao().insert(p) }
                loadedPages.add(p.copy(id = pid))
            }
            pages = loadedPages
            openPage(0)
        }
    }

    private fun openPage(index: Int) {
        val nb = notebook ?: return
        val maxPage = if (nb.pdfUri != null) (nb.pdfPageCount - 1).coerceAtLeast(0) else (pages.size - 1).coerceAtLeast(0)
        val targetIdx = index.coerceIn(0, maxPage)

        flushPendingSaves()
        saveCoverThumbnailIfPageOne()

        lifecycleScope.launch {
            val pageEntity = if (nb.pdfUri != null) {
                val existing = withContext(Dispatchers.IO) {
                    db.pageDao().getPdfPage(nb.id, targetIdx)
                }
                if (existing != null) existing else {
                    val p = PageEntity(
                        notebookId = nb.id,
                        pageIndex = targetIdx,
                        pdfPageIndex = targetIdx,
                        templateId = PaperTemplate.BLANK.id
                    )
                    val pid = withContext(Dispatchers.IO) { db.pageDao().insert(p) }
                    p.copy(id = pid)
                }
            } else {
                pages[targetIdx]
            }

            currentPage = pageEntity
            currentPageIdx = targetIdx
            binding.dryCanvas.template = PaperTemplate.fromId(pageEntity.templateId)
            val totalDisplay = if (nb.pdfUri != null) nb.pdfPageCount.coerceAtLeast(1) else pages.size
            binding.tvPageIndicator.text = "${targetIdx + 1} / $totalDisplay"

            if (nb.pdfUri != null) {
                val rendered = pdfManager.openAndRender(
                    uri = Uri.parse(nb.pdfUri),
                    pageIndex = targetIdx,
                    targetWidthPx = resources.displayMetrics.widthPixels.coerceAtLeast(1800)
                )
                if (rendered != null) {
                    currentPdfBitmap = rendered.bitmap
                    currentPdfBounds = rendered.worldBounds
                    binding.dryCanvas.setPdfOverlay(rendered.bitmap, rendered.worldBounds)
                    inputController.centerPageInViewport(
                        rendered.worldBounds.width(),
                        rendered.worldBounds.height()
                    )
                }
            } else {
                currentPdfBitmap = null
                currentPdfBounds = null
                binding.dryCanvas.setPdfOverlay(null, null)
                fitCurrentPage()
            }

            val entities = withContext(Dispatchers.IO) {
                db.strokeDao().getActiveStrokes(pageEntity.id)
            }
            val decoded = withContext(Dispatchers.Default) {
                entities.mapNotNull { e -> StrokeSerializer.fromEntity(e)?.let { it to e } }
            }
            binding.dryCanvas.strokeIndex.clear()
            entityCache.clear()
            for ((dec, entity) in decoded) {
                binding.dryCanvas.strokeIndex.addDecoded(dec)
                entityCache[entity.id] = entity
            }
            binding.dryCanvas.invalidate()
        }
    }

    private fun addNewPageAndOpen() {
        val nb = notebook ?: return
        if (nb.pdfUri != null) {
            Toast.makeText(this, "PDF page count is fixed", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val newPage = PageEntity(
                notebookId = nb.id,
                pageIndex = pages.size,
                templateId = binding.dryCanvas.template.id
            )
            val pid = withContext(Dispatchers.IO) { db.pageDao().insert(newPage) }
            pages.add(newPage.copy(id = pid))
            audioEngine.playTap()
            openPage(pages.size - 1)
        }
    }

    private fun fitCurrentPage() {
        val pdfBounds = currentPdfBounds
        val layoutMode = binding.dryCanvas.layoutMode
        if (pdfBounds != null) {
            inputController.centerPageInViewport(pdfBounds.width(), pdfBounds.height())
        } else if (layoutMode != PageLayoutMode.CONTINUOUS) {
            inputController.centerPageInViewport(layoutMode.widthRatio, layoutMode.heightRatio)
        } else {
            inputController.resetView()
        }
    }

    private fun pageUndoStack(): ArrayDeque<DeltaAction> =
        undoByPage.getOrPut(currentPage?.id ?: -1L) { ArrayDeque() }

    private fun pageRedoStack(): ArrayDeque<DeltaAction> =
        redoByPage.getOrPut(currentPage?.id ?: -1L) { ArrayDeque() }

    private fun scheduleAutoSave() {
        saveHandler.removeCallbacks(flushRunnable)
        saveHandler.postDelayed(flushRunnable, AUTOSAVE_DEBOUNCE_MS)
    }

    private fun flushPendingSaves() {
        val toUpsert = pendingUpserts.values.toList()
        val toDelete = pendingDeletes.toList()
        pendingUpserts.clear()
        pendingDeletes.clear()
        if (toUpsert.isEmpty() && toDelete.isEmpty()) return

        val pid = currentPage?.id
        val nbId = notebook?.id
        lifecycleScope.launch(Dispatchers.IO) {
            if (toUpsert.isNotEmpty()) db.strokeDao().upsertAll(toUpsert)
            if (toDelete.isNotEmpty()) db.strokeDao().softDelete(toDelete)
            if (pid != null) db.pageDao().touchPage(pid)
            if (nbId != null) db.notebookDao().touch(nbId)
        }
    }

    private fun saveCoverThumbnailIfPageOne() {
        val nb = notebook ?: return
        if (currentPageIdx != 0) return
        val thumbBmp = binding.dryCanvas.renderThumbnail(420, 280)
        lifecycleScope.launch(Dispatchers.IO) {
            val dir = File(filesDir, "thumbs").apply { mkdirs() }
            val file = File(dir, "nb_${nb.id}.png")
            FileOutputStream(file).use { thumbBmp.compress(Bitmap.CompressFormat.PNG, 85, it) }
            db.notebookDao().updateThumbnail(nb.id, file.absolutePath)
        }
    }

    private fun handleStrokeCommitted(event: StrokeCommitEvent) {
        val pid = currentPage?.id ?: return
        val entity = StrokeSerializer.toEntity(
            pageId = pid,
            stroke = event.stroke,
            brushKind = event.brushKind,
            colorArgb = event.colorArgb,
            nibAngleDeg = event.nibAngleDeg
        )
        binding.dryCanvas.strokeIndex.add(
            id = entity.id,
            stroke = event.stroke,
            brushKind = event.brushKind,
            colorArgb = event.colorArgb,
            baseColorArgb = event.colorArgb,
            nibAngleDeg = event.nibAngleDeg,
            bounds = RectF(entity.minX, entity.minY, entity.maxX, entity.maxY)
        )
        if (event.brushKind == BrushKind.FOUNTAIN || event.brushKind == BrushKind.CALLIGRAPHY) {
            binding.dryCanvas.registerWetSwell(
                strokeId = entity.id,
                swellStrength = event.inkSwell,
                flatness = event.flatness,
                tipTaper = event.tipTaper
            )
        }
        entityCache[entity.id] = entity
        pageUndoStack().addLast(DeltaAction.AddStroke(listOf(entity)))
        pageRedoStack().clear()

        pendingUpserts[entity.id] = entity
        pendingDeletes.remove(entity.id)
        lifecycleScope.launch(Dispatchers.IO) { db.strokeDao().upsert(entity) }
        scheduleAutoSave()
    }

    private fun handleWholeStrokesErased(entries: List<SpatialStrokeIndex.Entry>) {
        if (entries.isEmpty()) return
        val removedEntities = entries.mapNotNull { entityCache.remove(it.id) }
        if (removedEntities.isEmpty()) return
        audioEngine.playErasePop()
        pageUndoStack().addLast(DeltaAction.RemoveStroke(removedEntities))
        pageRedoStack().clear()
        for (e in removedEntities) {
            pendingDeletes.add(e.id)
            pendingUpserts.remove(e.id)
        }
        scheduleAutoSave()
    }

    private fun handleSegmentErased(result: SegmentEraseResult) {
        val pid = currentPage?.id ?: return
        val before = result.removedIds.mapNotNull { entityCache.remove(it) }
        val after = result.replacementStrokes.map { ev ->
            val entity = StrokeSerializer.toEntity(
                pageId = pid,
                stroke = ev.stroke,
                brushKind = ev.brushKind,
                colorArgb = ev.colorArgb,
                nibAngleDeg = ev.nibAngleDeg
            )
            entityCache[entity.id] = entity
            entity
        }
        pageUndoStack().addLast(DeltaAction.TransformStrokes(before, after))
        pageRedoStack().clear()
        for (e in before) {
            pendingDeletes.add(e.id)
            pendingUpserts.remove(e.id)
        }
        for (e in after) {
            pendingUpserts[e.id] = e
            pendingDeletes.remove(e.id)
        }
        scheduleAutoSave()
    }

    private fun handleLassoSelected(selected: List<SpatialStrokeIndex.Entry>, bounds: RectF) {
        val options = arrayOf(
            "Move (+60px right)",
            "Resize (1.2×)",
            "Duplicate",
            "Recolor (Blue)",
            "Delete"
        )
        AlertDialog.Builder(this)
            .setTitle("${selected.size} strokes selected")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> transformSelection(selected, bounds, 60f, 0f, 1f)
                    1 -> transformSelection(selected, bounds, 0f, 0f, 1.2f)
                    2 -> duplicateSelection(selected)
                    3 -> recolorSelection(selected, getColor(R.color.ink_blue))
                    4 -> deleteSelection(selected)
                }
                binding.dryCanvas.selectionWorldRect = null
            }
            .setOnCancelListener { binding.dryCanvas.selectionWorldRect = null }
            .show()
    }

    private fun transformSelection(
        selected: List<SpatialStrokeIndex.Entry>,
        bounds: RectF,
        tx: Float,
        ty: Float,
        scale: Float
    ) {
        val pid = currentPage?.id ?: return
        val before = selected.mapNotNull { entityCache.remove(it.id) }
        val after = ArrayList<StrokeEntity>()
        val px = bounds.centerX(); val py = bounds.centerY()
        for (entry in selected) {
            binding.dryCanvas.strokeIndex.remove(entry.id)
            val transformed = StrokeSerializer.transformStroke(
                entry.stroke, tx, ty, scale, px, py, entry.brushKind, entry.baseColorArgb
            )
            val newEntity = StrokeSerializer.toEntity(pid, transformed, entry.brushKind, entry.baseColorArgb, entry.nibAngleDeg)
            binding.dryCanvas.strokeIndex.add(newEntity.id, transformed, entry.brushKind, entry.colorArgb, entry.baseColorArgb, entry.nibAngleDeg)
            entityCache[newEntity.id] = newEntity
            after.add(newEntity)
            pendingDeletes.add(entry.id)
            pendingUpserts[newEntity.id] = newEntity
        }
        binding.dryCanvas.invalidate()
        pageUndoStack().addLast(DeltaAction.TransformStrokes(before, after))
        pageRedoStack().clear()
        scheduleAutoSave()
    }

    private fun duplicateSelection(selected: List<SpatialStrokeIndex.Entry>) {
        val pid = currentPage?.id ?: return
        val created = ArrayList<StrokeEntity>()
        for (entry in selected) {
            val dup = StrokeSerializer.transformStroke(entry.stroke, 36f, 36f, 1f, 0f, 0f, entry.brushKind, entry.baseColorArgb)
            val entity = StrokeSerializer.toEntity(pid, dup, entry.brushKind, entry.baseColorArgb, entry.nibAngleDeg)
            binding.dryCanvas.strokeIndex.add(entity.id, dup, entry.brushKind, entry.colorArgb, entry.baseColorArgb, entry.nibAngleDeg)
            entityCache[entity.id] = entity
            created.add(entity)
            pendingUpserts[entity.id] = entity
        }
        binding.dryCanvas.invalidate()
        pageUndoStack().addLast(DeltaAction.AddStroke(created))
        pageRedoStack().clear()
        scheduleAutoSave()
    }

    private fun recolorSelection(selected: List<SpatialStrokeIndex.Entry>, newColorArgb: Int) {
        val pid = currentPage?.id ?: return
        val before = selected.mapNotNull { entityCache.remove(it.id) }
        val after = ArrayList<StrokeEntity>()
        for (entry in selected) {
            binding.dryCanvas.strokeIndex.remove(entry.id)
            val recolored = StrokeSerializer.transformStroke(entry.stroke, 0f, 0f, 1f, 0f, 0f, entry.brushKind, newColorArgb)
            val newEntity = StrokeSerializer.toEntity(pid, recolored, entry.brushKind, newColorArgb, entry.nibAngleDeg)
            binding.dryCanvas.strokeIndex.add(newEntity.id, recolored, entry.brushKind, BrushFactory.effectiveColor(entry.brushKind, newColorArgb), newColorArgb, entry.nibAngleDeg)
            entityCache[newEntity.id] = newEntity
            after.add(newEntity)
            pendingDeletes.add(entry.id)
            pendingUpserts[newEntity.id] = newEntity
        }
        binding.dryCanvas.invalidate()
        pageUndoStack().addLast(DeltaAction.TransformStrokes(before, after))
        pageRedoStack().clear()
        scheduleAutoSave()
    }

    private fun deleteSelection(selected: List<SpatialStrokeIndex.Entry>) {
        for (e in selected) binding.dryCanvas.strokeIndex.remove(e.id)
        binding.dryCanvas.invalidate()
        handleWholeStrokesErased(selected)
    }

    private fun applyEntities(toRemove: List<StrokeEntity>, toAdd: List<StrokeEntity>) {
        for (e in toRemove) {
            binding.dryCanvas.strokeIndex.remove(e.id)
            entityCache.remove(e.id)
            pendingDeletes.add(e.id)
            pendingUpserts.remove(e.id)
        }
        for (e in toAdd) {
            StrokeSerializer.fromEntity(e)?.let { dec ->
                binding.dryCanvas.strokeIndex.addDecoded(dec)
                entityCache[e.id] = e
            }
            pendingUpserts[e.id] = e
            pendingDeletes.remove(e.id)
        }
        binding.dryCanvas.invalidate()
        scheduleAutoSave()
    }

    private fun performUndo() {
        val action = pageUndoStack().removeLastOrNull() ?: return
        audioEngine.playTap()
        pageRedoStack().addLast(action)
        when (action) {
            is DeltaAction.AddStroke -> applyEntities(action.entities, emptyList())
            is DeltaAction.RemoveStroke -> applyEntities(emptyList(), action.entities)
            is DeltaAction.TransformStrokes -> applyEntities(action.after, action.before)
        }
    }

    private fun performRedo() {
        val action = pageRedoStack().removeLastOrNull() ?: return
        audioEngine.playTap()
        pageUndoStack().addLast(action)
        when (action) {
            is DeltaAction.AddStroke -> applyEntities(emptyList(), action.entities)
            is DeltaAction.RemoveStroke -> applyEntities(action.entities, emptyList())
            is DeltaAction.TransformStrokes -> applyEntities(action.before, action.after)
        }
    }

    private fun selectActiveVisualTool(selected: ActiveTool) {
        inputController.activeTool = selected
        val penSlots = listOf(
            Triple(binding.slotBallpoint, binding.iconBallpoint, ActiveTool.BALLPOINT),
            Triple(binding.slotFountain, binding.iconFountain, ActiveTool.FOUNTAIN),
            Triple(binding.slotCalligraphy, binding.iconCalligraphy, ActiveTool.CALLIGRAPHY),
            Triple(binding.slotHighlighter, binding.iconHighlighter, ActiveTool.HIGHLIGHTER)
        )
        for ((slot, icon, tool) in penSlots) {
            val active = tool == selected
            slot.setBackgroundResource(if (active) R.drawable.bg_tool_active else 0)
            icon.imageTintList = ColorStateList.valueOf(
                getColor(if (active) R.color.accent else R.color.text_primary)
            )
        }
        val eraseActive = selected == ActiveTool.ERASER
        binding.btnEraser.setBackgroundResource(if (eraseActive) R.drawable.bg_tool_active else 0)
        binding.btnEraser.imageTintList = ColorStateList.valueOf(
            getColor(if (eraseActive) R.color.accent else R.color.text_primary)
        )
        val lassoActive = selected == ActiveTool.LASSO
        binding.btnLasso.setBackgroundResource(if (lassoActive) R.drawable.bg_tool_active else 0)
        binding.btnLasso.imageTintList = ColorStateList.valueOf(
            getColor(if (lassoActive) R.color.accent else R.color.text_primary)
        )
    }

    private fun setupToolbar() {
        updatePenUnderlines()

        fun handlePenSlotClick(tool: ActiveTool, kind: BrushKind) {
            if (inputController.activeTool == tool) {
                // Tap active pen -> toggle Notein-style Pen Inspector popover!
                val show = binding.penInspectorCard.visibility != View.VISIBLE
                dismissAllPopovers()
                if (show) openPenInspector(kind)
            } else {
                dismissAllPopovers()
                applyActivePenToController(kind)
                selectActiveVisualTool(tool)
            }
        }

        binding.slotBallpoint.setOnClickListener { handlePenSlotClick(ActiveTool.BALLPOINT, BrushKind.BALLPOINT) }
        binding.slotFountain.setOnClickListener { handlePenSlotClick(ActiveTool.FOUNTAIN, BrushKind.FOUNTAIN) }
        binding.slotCalligraphy.setOnClickListener { handlePenSlotClick(ActiveTool.CALLIGRAPHY, BrushKind.CALLIGRAPHY) }
        binding.slotHighlighter.setOnClickListener { handlePenSlotClick(ActiveTool.HIGHLIGHTER, BrushKind.HIGHLIGHTER) }

        binding.btnEraser.setOnClickListener {
            if (inputController.activeTool == ActiveTool.ERASER) {
                val show = binding.eraserInspectorCard.visibility != View.VISIBLE
                dismissAllPopovers()
                binding.eraserInspectorCard.visibility = if (show) View.VISIBLE else View.GONE
            } else {
                dismissAllPopovers()
                selectActiveVisualTool(ActiveTool.ERASER)
            }
        }
        binding.btnLasso.setOnClickListener {
            dismissAllPopovers()
            selectActiveVisualTool(ActiveTool.LASSO)
        }

        val quickColors = listOf(
            binding.colorWhite to getColor(R.color.ink_white),
            binding.colorBlue to getColor(R.color.ink_blue),
            binding.colorRed to getColor(R.color.ink_red),
            binding.colorGreen to getColor(R.color.ink_green),
            binding.colorAmber to getColor(R.color.ink_amber)
        )
        for ((v, col) in quickColors) {
            v.setOnClickListener {
                val kind = inputController.currentBrushKind()
                val updated = (penConfigs[kind] ?: PenConfig.defaultFor(kind)).copy(colorArgb = col)
                savePenConfig(kind, updated)
                applyActivePenToController(kind)
                if (binding.penInspectorCard.visibility == View.VISIBLE) {
                    refreshInspectorUi(kind, updated)
                }
                if (inputController.activeTool == ActiveTool.ERASER || inputController.activeTool == ActiveTool.LASSO) {
                    selectActiveVisualTool(ActiveTool.FOUNTAIN)
                }
            }
        }

        binding.btnUndo.setOnClickListener { performUndo() }
        binding.btnRedo.setOnClickListener { performRedo() }
        binding.btnResetView.setOnClickListener { fitCurrentPage() }

        binding.btnHome.setOnClickListener { finish() }
        binding.btnPrevPage.setOnClickListener { openPage(currentPageIdx - 1) }
        binding.btnNextPage.setOnClickListener { openPage(currentPageIdx + 1) }
        binding.btnAddPage.setOnClickListener { addNewPageAndOpen() }

        binding.btnTemplate.setOnClickListener { showPaperStudioDialog() }
        fun updateLineSnapChip() {
            val on = binding.dryCanvas.lineSnapEnabled
            binding.btnLineSnap.setBackgroundResource(if (on) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
            binding.btnLineSnap.setTextColor(getColor(if (on) R.color.accent else R.color.text_muted))
            binding.btnLineSnap.text = if (on) "Line Snap" else "Freehand"
        }
        updateLineSnapChip()
        binding.btnLineSnap.setOnClickListener {
            binding.dryCanvas.lineSnapEnabled = !binding.dryCanvas.lineSnapEnabled
            prefs.edit().putBoolean("line_snap", binding.dryCanvas.lineSnapEnabled).apply()
            updateLineSnapChip()
            audioEngine.playTap()
            Toast.makeText(
                this,
                if (binding.dryCanvas.lineSnapEnabled) "Line Snap ON · strokes sit cleanly on lines"
                else "Freehand writing mode",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnBarrelToggle.setOnClickListener {
            inputController.barrelButtonTool =
                if (inputController.barrelButtonTool == ActiveTool.ERASER) ActiveTool.LASSO else ActiveTool.ERASER
            binding.btnBarrelToggle.text =
                if (inputController.barrelButtonTool == ActiveTool.ERASER) "Btn: Erase" else "Btn: Lasso"
        }

        updateAudioIcon()
        binding.btnAudioToggle.setOnClickListener { showAudioVolumeDialog() }
        binding.btnExport.setOnClickListener { exportCurrentPagePdf() }
    }

    private fun setupPenInspector() {
        binding.btnCloseInspector.setOnClickListener { dismissAllPopovers() }

        // Build full 8-color swatch row inside inspector
        binding.inspectorPaletteRow.removeAllViews()
        for (col in paletteColors) {
            val dot = View(this).apply {
                val size = (28 * resources.displayMetrics.density).toInt()
                val margin = (6 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply { setMargins(margin, 0, margin, 0) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(col)
                    setStroke(2, Color.parseColor("#55FFFFFF"))
                }
                setOnClickListener {
                    val kind = inputController.currentBrushKind()
                    val cfg = (penConfigs[kind] ?: PenConfig.defaultFor(kind)).copy(colorArgb = col)
                    savePenConfig(kind, cfg)
                    applyActivePenToController(kind)
                    refreshInspectorUi(kind, cfg)
                }
            }
            binding.inspectorPaletteRow.addView(dot)
        }

        fun updateCurrent(block: (PenConfig) -> PenConfig) {
            if (suppressInspectorEvents) return
            val kind = inputController.currentBrushKind()
            val next = block(penConfigs[kind] ?: PenConfig.defaultFor(kind))
            savePenConfig(kind, next)
            applyActivePenToController(kind)
            refreshInspectorUi(kind, next)
        }

        fun attachSeek(seek: SeekBar, onChange: (Int) -> Unit) {
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onChange(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        attachSeek(binding.seekThickness) { p -> updateCurrent { it.copy(sizePx = (1f + p * 0.85f)) } }
        attachSeek(binding.seekOpacity) { p -> updateCurrent { it.copy(opacity = (p / 100f).coerceIn(0.15f, 1.0f)) } }
        attachSeek(binding.seekNibAngle) { p -> updateCurrent { it.copy(nibAngleDeg = p.toFloat()) } }
        attachSeek(binding.seekFlatness) { p -> updateCurrent { it.copy(nibFlatness = p / 100f) } }
        attachSeek(binding.seekPressure) { p -> updateCurrent { it.copy(pressureSensitivity = p / 100f) } }
        attachSeek(binding.seekInkSwell) { p -> updateCurrent { it.copy(inkFlowSwell = p / 100f) } }

        val angleChips = listOf(
            binding.chipAngle0 to 0f,
            binding.chipAngle30 to 30f,
            binding.chipAngle45 to 45f,
            binding.chipAngle60 to 60f
        )
        for ((chip, angle) in angleChips) {
            chip.setOnClickListener {
                audioEngine.playTap()
                updateCurrent { it.copy(nibAngleDeg = angle) }
            }
        }
    }

    private fun openPenInspector(kind: BrushKind) {
        val cfg = penConfigs[kind] ?: PenConfig.defaultFor(kind)
        refreshInspectorUi(kind, cfg)
        binding.penInspectorCard.visibility = View.VISIBLE
    }

    private fun refreshInspectorUi(kind: BrushKind, cfg: PenConfig) {
        suppressInspectorEvents = true
        binding.tvInspectorTitle.text = when (kind) {
            BrushKind.BALLPOINT -> "Ballpoint Pen"
            BrushKind.FOUNTAIN -> "Fountain Pen"
            BrushKind.CALLIGRAPHY -> "Calligraphy Chisel"
            BrushKind.HIGHLIGHTER -> "Highlighter"
        }
        val showNib = kind == BrushKind.FOUNTAIN || kind == BrushKind.CALLIGRAPHY
        binding.nibPhysicsSection.visibility = if (showNib) View.VISIBLE else View.GONE
        binding.tvInspectorBadge.text = if (showNib) {
            "${"%.1f".format(cfg.sizePx)}px · ${cfg.nibAngleDeg.toInt()}°"
        } else {
            "${"%.1f".format(cfg.sizePx)}px · ${(cfg.opacity * 100).toInt()}%"
        }
        binding.seekThickness.progress = ((cfg.sizePx - 1f) / 0.85f).toInt().coerceIn(0, 40)
        binding.tvThicknessVal.text = "%.1f".format(cfg.sizePx)
        binding.seekOpacity.progress = (cfg.opacity * 100).toInt().coerceIn(15, 100)
        binding.tvOpacityVal.text = "${(cfg.opacity * 100).toInt()}%"
        binding.seekNibAngle.progress = cfg.nibAngleDeg.toInt().coerceIn(0, 90)
        binding.tvNibAngleVal.text = "${cfg.nibAngleDeg.toInt()}°"
        binding.seekFlatness.progress = (cfg.nibFlatness * 100).toInt().coerceIn(0, 100)
        binding.tvFlatnessVal.text = "${(cfg.nibFlatness * 100).toInt()}%"
        binding.seekPressure.progress = (cfg.pressureSensitivity * 100).toInt().coerceIn(0, 100)
        binding.tvPressureVal.text = "${(cfg.pressureSensitivity * 100).toInt()}%"
        binding.seekInkSwell.progress = (cfg.inkFlowSwell * 100).toInt().coerceIn(0, 100)
        binding.tvInkSwellVal.text = "${(cfg.inkFlowSwell * 100).toInt()}%"

        binding.strokePreview.brushKind = kind
        binding.strokePreview.config = cfg
        suppressInspectorEvents = false
    }

    private fun setupEraserInspector() {
        fun updateModeChips() {
            val whole = inputController.eraserMode == EraserMode.WHOLE_STROKE
            binding.chipEraseWhole.setBackgroundResource(if (whole) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
            binding.chipEraseWhole.setTextColor(getColor(if (whole) R.color.text_primary else R.color.text_muted))
            binding.chipEraseSegment.setBackgroundResource(if (!whole) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
            binding.chipEraseSegment.setTextColor(getColor(if (!whole) R.color.text_primary else R.color.text_muted))
        }
        updateModeChips()
        binding.chipEraseWhole.setOnClickListener {
            inputController.eraserMode = EraserMode.WHOLE_STROKE
            updateModeChips()
        }
        binding.chipEraseSegment.setOnClickListener {
            inputController.eraserMode = EraserMode.SEGMENT
            updateModeChips()
        }
        binding.btnClearPage.setOnClickListener {
            dismissAllPopovers()
            val all = binding.dryCanvas.strokeIndex.allEntries()
            if (all.isNotEmpty()) {
                binding.dryCanvas.strokeIndex.clear()
                binding.dryCanvas.invalidate()
                handleWholeStrokesErased(all)
            }
        }
    }

    /**
     * Studio Paper & Page dialog showing visual template previews, paper background themes,
     * page size selector (Scroll / A4 / Letter / 16:10), and spacing!
     */
    private fun showPaperStudioDialog() {
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        fun sectionTitle(txt: String) = TextView(this).apply {
            text = txt
            textSize = 12f
            setTextColor(getColor(R.color.text_muted))
            setPadding(0, (12 * density).toInt(), 0, (6 * density).toInt())
        }

        // 1. Paper Template visual cards (live selection highlight!)
        root.addView(sectionTitle("TEMPLATE"))
        val tplScroll = HorizontalScrollView(this)
        val tplRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tplCards = mutableListOf<Triple<PaperTemplate, LinearLayout, ImageView>>()
        val themeChips = mutableListOf<Pair<PaperTheme, TextView>>()
        val sizeChips = mutableListOf<Pair<PageLayoutMode, TextView>>()
        val spacingChips = mutableListOf<Pair<Float, TextView>>()

        fun refreshDialogSelection() {
            for ((tpl, card, iv) in tplCards) {
                card.setBackgroundResource(
                    if (tpl == binding.dryCanvas.template) R.drawable.bg_tool_active else R.drawable.bg_card_dark
                )
                iv.setImageBitmap(TemplatePreview.render(tpl, 192, 136, binding.dryCanvas.paperTheme))
            }
            for ((theme, chip) in themeChips) {
                chip.setBackgroundResource(
                    if (theme == binding.dryCanvas.paperTheme) R.drawable.bg_chip_active else R.drawable.bg_chip_idle
                )
            }
            for ((mode, chip) in sizeChips) {
                chip.setBackgroundResource(
                    if (mode == binding.dryCanvas.layoutMode) R.drawable.bg_chip_active else R.drawable.bg_chip_idle
                )
            }
            for ((px, chip) in spacingChips) {
                chip.setBackgroundResource(
                    if (kotlin.math.abs(binding.dryCanvas.gridSpacing - px) < 2f) R.drawable.bg_chip_active else R.drawable.bg_chip_idle
                )
            }
        }

        for (tpl in PaperTemplate.entries) {
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams((96 * density).toInt(), (68 * density).toInt())
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(10, 10, 10, 8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 12 }
                val tv = TextView(this@MainActivity).apply {
                    text = tpl.label
                    textSize = 11f
                    setTextColor(getColor(R.color.text_primary))
                    setPadding(0, 6, 0, 0)
                }
                addView(iv); addView(tv)
                setOnClickListener {
                    binding.dryCanvas.template = tpl
                    currentPage?.let { p ->
                        lifecycleScope.launch(Dispatchers.IO) { db.pageDao().updateTemplate(p.id, tpl.id) }
                    }
                    refreshDialogSelection()
                    audioEngine.playTap()
                }
            }
            tplCards.add(Triple(tpl, card, iv))
            tplRow.addView(card)
        }
        tplScroll.addView(tplRow)
        root.addView(tplScroll)

        // 2. Paper Theme chips
        root.addView(sectionTitle("PAPER TONE"))
        val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (theme in PaperTheme.entries) {
            val chip = TextView(this).apply {
                text = theme.label
                textSize = 12f
                setPadding(18, 12, 18, 12)
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener {
                    binding.dryCanvas.paperTheme = theme
                    prefs.edit().putInt("paper_theme", theme.id).apply()
                    refreshDialogSelection()
                    audioEngine.playTap()
                }
            }
            themeChips.add(theme to chip)
            themeRow.addView(chip)
        }
        root.addView(themeRow)

        // 3. Page Size / Layout chips
        root.addView(sectionTitle("PAGE SIZE"))
        val sizeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (mode in PageLayoutMode.entries) {
            val chip = TextView(this).apply {
                text = mode.label
                textSize = 12f
                setPadding(20, 12, 20, 12)
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener {
                    binding.dryCanvas.layoutMode = mode
                    notebook?.let { nb ->
                        lifecycleScope.launch(Dispatchers.IO) { db.notebookDao().updateLayoutMode(nb.id, mode.id) }
                    }
                    fitCurrentPage()
                    refreshDialogSelection()
                    audioEngine.playTap()
                }
            }
            sizeChips.add(mode to chip)
            sizeRow.addView(chip)
        }
        root.addView(sizeRow)

        // 4. Grid/Rule Spacing
        root.addView(sectionTitle("LINE SPACING"))
        val spacingRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, px) in listOf("Compact" to 44f, "Normal" to 60f, "Wide" to 80f)) {
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                setPadding(20, 12, 20, 12)
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener {
                    binding.dryCanvas.gridSpacing = px
                    prefs.edit().putFloat("grid_spacing", px).apply()
                    refreshDialogSelection()
                    audioEngine.playTap()
                }
            }
            spacingChips.add(px to chip)
            spacingRow.addView(chip)
        }
        spacingRow.let { root.addView(it) }

        // 5. Neat Cornell / Ruled Handwriting Guides
        root.addView(sectionTitle("WRITING GUIDES"))
        val guideRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val snapGuideChip = TextView(this).apply {
            textSize = 12f
            setPadding(20, 12, 20, 12)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8 }
        }
        val xHeightChip = TextView(this).apply {
            textSize = 12f
            setPadding(20, 12, 20, 12)
            setTextColor(getColor(R.color.text_primary))
        }
        fun refreshGuides() {
            snapGuideChip.text = if (binding.dryCanvas.lineSnapEnabled) "✓ Sit on Line" else "Sit on Line"
            snapGuideChip.setBackgroundResource(if (binding.dryCanvas.lineSnapEnabled) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
            xHeightChip.text = if (binding.dryCanvas.showXHeightGuide) "✓ x-Height Guide" else "x-Height Guide"
            xHeightChip.setBackgroundResource(if (binding.dryCanvas.showXHeightGuide) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
        }
        snapGuideChip.setOnClickListener {
            binding.dryCanvas.lineSnapEnabled = !binding.dryCanvas.lineSnapEnabled
            prefs.edit().putBoolean("line_snap", binding.dryCanvas.lineSnapEnabled).apply()
            binding.btnLineSnap.setBackgroundResource(if (binding.dryCanvas.lineSnapEnabled) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
            binding.btnLineSnap.setTextColor(getColor(if (binding.dryCanvas.lineSnapEnabled) R.color.accent else R.color.text_muted))
            binding.btnLineSnap.text = if (binding.dryCanvas.lineSnapEnabled) "Line Snap" else "Freehand"
            refreshGuides()
            audioEngine.playTap()
        }
        xHeightChip.setOnClickListener {
            binding.dryCanvas.showXHeightGuide = !binding.dryCanvas.showXHeightGuide
            prefs.edit().putBoolean("xheight_guide", binding.dryCanvas.showXHeightGuide).apply()
            refreshGuides()
            audioEngine.playTap()
        }
        refreshGuides()
        guideRow.addView(snapGuideChip)
        guideRow.addView(xHeightChip)
        root.addView(guideRow)
        refreshDialogSelection()

        AlertDialog.Builder(this)
            .setTitle("Paper Studio")
            .setView(root)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun updateAudioIcon() {
        binding.btnAudioToggle.setImageResource(
            if (audioEngine.muted) R.drawable.ic_audio_off else R.drawable.ic_audio_on
        )
        binding.btnAudioToggle.imageTintList = ColorStateList.valueOf(
            getColor(
                when {
                    audioEngine.muted -> R.color.text_muted
                    audioEngine.volumePercent >= 200 -> R.color.ink_amber
                    else -> R.color.text_primary
                }
            )
        )
    }

    private fun showAudioVolumeDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 32, 56, 16)
        }
        val label = TextView(this).apply {
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            text = volumeLabel(audioEngine.volumePercent)
        }
        val seek = SeekBar(this).apply {
            max = StylusAudioEngine.MAX_VOLUME_PCT
            progress = audioEngine.volumePercent
            setPadding(0, 24, 0, 24)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    audioEngine.volumePercent = progress
                    label.text = volumeLabel(progress)
                    updateAudioIcon()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) { audioEngine.playSnapLock() }
            })
        }
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for ((name, pct) in listOf("Mute" to 0, "Low" to 50, "Med" to 120, "Loud" to 200, "Max" to 300)) {
            presets.addView(TextView(this).apply {
                text = name
                textSize = 12f
                setPadding(18, 12, 18, 12)
                setTextColor(getColor(if (pct == 300) R.color.ink_amber else R.color.accent))
                setOnClickListener {
                    seek.progress = pct
                    audioEngine.volumePercent = pct
                    label.text = volumeLabel(pct)
                    updateAudioIcon()
                    audioEngine.playSnapLock()
                }
            })
        }
        container.addView(label); container.addView(seek); container.addView(presets)
        AlertDialog.Builder(this)
            .setTitle("Writing Sound Volume")
            .setView(container)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun volumeLabel(pct: Int): String = when {
        pct == 0 -> "0% · Muted"
        pct < 80 -> "$pct% · Low"
        pct < 160 -> "$pct% · Normal"
        pct < 240 -> "$pct% · Loud"
        else -> "$pct% · Extreme Loud"
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggablePill() {
        var downRawX = 0f; var downRawY = 0f; var startX = 0f; var startY = 0f
        binding.toolbarDragHandle.setOnTouchListener { _, event ->
            val pill = binding.floatingToolbar
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX; downRawY = event.rawY; startX = pill.x; startY = pill.y; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (binding.rootContainer.width - pill.width).toFloat().coerceAtLeast(0f)
                    val maxY = (binding.rootContainer.height - pill.height).toFloat().coerceAtLeast(0f)
                    pill.x = (startX + (event.rawX - downRawX)).coerceIn(0f, maxX)
                    pill.y = (startY + (event.rawY - downRawY)).coerceIn(0f, maxY)
                    true
                }
                else -> false
            }
        }
    }

    private fun exportCurrentPagePdf() {
        lifecycleScope.launch {
            val strokes = binding.dryCanvas.strokeIndex.allEntries().map { it.stroke }
            val file = pdfManager.exportToPdf(
                outputName = "inkpad_p${currentPageIdx + 1}_${System.currentTimeMillis()}",
                strokes = strokes,
                pdfBitmap = currentPdfBitmap,
                worldBounds = currentPdfBounds
            )
            val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", file)
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "Export PDF"
                )
            )
        }
    }
}
