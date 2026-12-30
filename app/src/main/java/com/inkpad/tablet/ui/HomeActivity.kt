package com.inkpad.tablet.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.inkpad.tablet.InkPadApp
import com.inkpad.tablet.R
import com.inkpad.tablet.data.FolderEntity
import com.inkpad.tablet.data.NotebookEntity
import com.inkpad.tablet.data.PageEntity
import com.inkpad.tablet.data.PageLayoutMode
import com.inkpad.tablet.data.PaperTemplate
import com.inkpad.tablet.databinding.ActivityHomeBinding
import com.inkpad.tablet.pdf.PdfAnnotationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private val db by lazy { (application as InkPadApp).database }

    private var currentFolderId: Long? = null
    private var currentFolderName: String = "InkPad"
    private val folders = mutableListOf<FolderEntity>()
    private val notebooks = mutableListOf<NotebookEntity>()

    private lateinit var folderAdapter: FolderAdapter
    private lateinit var notebookAdapter: NotebookAdapter
    private val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    private val importPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            createPdfNotebook(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        folderAdapter = FolderAdapter(folders) { folder ->
            currentFolderId = folder.id
            currentFolderName = folder.name
            refreshLibrary()
        }
        binding.rvFolders.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvFolders.adapter = folderAdapter

        val spanCount = if (resources.configuration.screenWidthDp >= 900) 4 else 2
        notebookAdapter = NotebookAdapter(
            items = notebooks,
            dateFmt = dateFmt,
            onClick = { openNotebook(it.id) },
            onLongClick = { showNotebookOptions(it) }
        )
        binding.rvNotebooks.layoutManager = GridLayoutManager(this, spanCount)
        binding.rvNotebooks.adapter = notebookAdapter

        binding.btnBackFolder.setOnClickListener {
            currentFolderId = null
            currentFolderName = "InkPad"
            refreshLibrary()
        }
        binding.btnNewFolder.setOnClickListener { showCreateFolderDialog() }
        binding.btnNewNotebook.setOnClickListener { showCreateNotebookDialog() }
        binding.btnImportPdfHome.setOnClickListener {
            importPdfLauncher.launch(arrayOf("application/pdf"))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLibrary()
    }

    private fun refreshLibrary() {
        binding.tvHeaderTitle.text = currentFolderName
        binding.btnBackFolder.visibility = if (currentFolderId != null) View.VISIBLE else View.GONE

        lifecycleScope.launch {
            val loadedFolders = withContext(Dispatchers.IO) {
                if (currentFolderId == null) db.folderDao().getAllFolders() else emptyList()
            }
            val loadedNotebooks = withContext(Dispatchers.IO) {
                db.notebookDao().getNotebooksInFolder(currentFolderId)
            }
            folders.clear()
            folders.addAll(loadedFolders)
            binding.rvFolders.visibility = if (loadedFolders.isEmpty()) View.GONE else View.VISIBLE
            folderAdapter.notifyDataSetChanged()

            notebooks.clear()
            notebooks.addAll(loadedNotebooks)
            binding.tvEmptyState.visibility = if (loadedNotebooks.isEmpty()) View.VISIBLE else View.GONE
            notebookAdapter.notifyDataSetChanged()
        }
    }

    private fun showCreateFolderDialog() {
        val input = EditText(this).apply {
            hint = "Folder name"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("New Folder")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Folder" }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        db.folderDao().insert(FolderEntity(name = name))
                    }
                    refreshLibrary()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCreateNotebookDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val titleInput = EditText(this).apply {
            hint = "Notebook title"
        }
        container.addView(titleInput)

        val templates = PaperTemplate.entries.toTypedArray()
        var chosenTemplate = PaperTemplate.DOT_GRID

        // Visual mini-preview strip showing how each dark AMOLED page actually looks
        val scroll = android.widget.HorizontalScrollView(this).apply {
            setPadding(0, 24, 0, 12)
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cards = mutableListOf<Pair<PaperTemplate, LinearLayout>>()

        fun updateSelection() {
            for ((tpl, card) in cards) {
                card.setBackgroundResource(
                    if (tpl == chosenTemplate) R.drawable.bg_tool_active else R.drawable.bg_card_dark
                )
            }
        }

        for (tpl in templates) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(12, 12, 12, 10)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 12 }
                layoutParams = lp
            }
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(170, 118)
                setImageBitmap(com.inkpad.tablet.ink.TemplatePreview.render(tpl, 170, 118))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(this).apply {
                text = tpl.label
                textSize = 12f
                setPadding(0, 6, 0, 0)
                setTextColor(getColor(R.color.text_primary))
            }
            card.addView(iv)
            card.addView(tv)
            card.setOnClickListener {
                chosenTemplate = tpl
                updateSelection()
            }
            cards.add(tpl to card)
            strip.addView(card)
        }
        updateSelection()
        scroll.addView(strip)
        container.addView(scroll)

        AlertDialog.Builder(this)
            .setTitle("New Notebook")
            .setView(container)
            .setPositiveButton("Next: Layout") { _, _ ->
                val title = titleInput.text.toString().trim().ifEmpty { "Untitled Note" }
                showLayoutPicker(title, chosenTemplate)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLayoutPicker(title: String, template: PaperTemplate) {
        val modes = PageLayoutMode.entries.toTypedArray()
        val labels = modes.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Page Layout")
            .setItems(labels) { _, which ->
                val layoutMode = modes[which]
                lifecycleScope.launch {
                    val nbId = withContext(Dispatchers.IO) {
                        val id = db.notebookDao().insert(
                            NotebookEntity(
                                folderId = currentFolderId,
                                title = title,
                                templateId = template.id,
                                layoutModeId = layoutMode.id
                            )
                        )
                        db.pageDao().insert(
                            PageEntity(
                                notebookId = id,
                                pageIndex = 0,
                                templateId = template.id
                            )
                        )
                        id
                    }
                    openNotebook(nbId)
                }
            }
            .show()
    }

    private fun createPdfNotebook(uri: Uri) {
        lifecycleScope.launch {
            val pdfMgr = PdfAnnotationManager(this@HomeActivity)
            val pageCount = pdfMgr.getPageCount(uri).coerceAtLeast(1)
            pdfMgr.close()
            val title = uri.lastPathSegment?.substringAfterLast('/')?.removeSuffix(".pdf")
                ?.ifBlank { "PDF Note" } ?: "PDF Note"

            val nbId = withContext(Dispatchers.IO) {
                val id = db.notebookDao().insert(
                    NotebookEntity(
                        folderId = currentFolderId,
                        title = title,
                        templateId = PaperTemplate.BLANK.id,
                        layoutModeId = PageLayoutMode.A4.id,
                        pdfUri = uri.toString(),
                        pdfPageCount = pageCount
                    )
                )
                db.pageDao().insert(
                    PageEntity(
                        notebookId = id,
                        pageIndex = 0,
                        pdfPageIndex = 0,
                        templateId = PaperTemplate.BLANK.id
                    )
                )
                id
            }
            openNotebook(nbId)
        }
    }

    private fun showNotebookOptions(notebook: NotebookEntity) {
        AlertDialog.Builder(this)
            .setTitle(notebook.title)
            .setItems(arrayOf("Open", "Delete Notebook")) { _, which ->
                if (which == 0) {
                    openNotebook(notebook.id)
                } else {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            db.strokeDao().deleteAllForNotebook(notebook.id)
                            db.pageDao().deleteAllForNotebook(notebook.id)
                            db.notebookDao().delete(notebook.id)
                            notebook.thumbnailPath?.let { File(it).delete() }
                        }
                        refreshLibrary()
                    }
                }
            }
            .show()
    }

    private fun openNotebook(notebookId: Long) {
        startActivity(
            Intent(this, MainActivity::class.java).putExtra(
                MainActivity.EXTRA_NOTEBOOK_ID,
                notebookId
            )
        )
    }

    private class FolderAdapter(
        private val items: List<FolderEntity>,
        private val onClick: (FolderEntity) -> Unit
    ) : RecyclerView.Adapter<FolderAdapter.VH>() {
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tvFolderName)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tv.text = "📁  ${item.name}"
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size
    }

    private class NotebookAdapter(
        private val items: List<NotebookEntity>,
        private val dateFmt: SimpleDateFormat,
        private val onClick: (NotebookEntity) -> Unit,
        private val onLongClick: (NotebookEntity) -> Unit
    ) : RecyclerView.Adapter<NotebookAdapter.VH>() {
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val iv: ImageView = v.findViewById(R.id.ivCoverThumb)
            val title: TextView = v.findViewById(R.id.tvNotebookTitle)
            val meta: TextView = v.findViewById(R.id.tvNotebookMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_notebook, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            val badge = if (item.pdfUri != null) "PDF · ${item.pdfPageCount}p · " else ""
            holder.meta.text = "$badge${dateFmt.format(Date(item.updatedAt))}"
            val thumbFile = item.thumbnailPath?.let { File(it) }
            if (thumbFile != null && thumbFile.exists() && thumbFile.length() > 1600L) {
                holder.iv.setImageBitmap(BitmapFactory.decodeFile(thumbFile.absolutePath))
            } else {
                val tpl = PaperTemplate.fromId(item.templateId)
                holder.iv.setImageBitmap(com.inkpad.tablet.ink.TemplatePreview.render(tpl, 340, 220))
            }
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size
    }
}
