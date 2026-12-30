package com.inkpad.tablet.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * On-demand PDF rendering via PdfRenderer scaled to viewport DPI, with vector
 * strokes kept on a separate layer keyed by pdfPageIndex and flattened only on export.
 */
class PdfAnnotationManager(private val context: Context) {

    data class RenderedPage(
        val bitmap: Bitmap,
        val worldBounds: RectF,
        val pageCount: Int,
        val pageIndex: Int
    )

    private var currentPfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var activeUri: Uri? = null

    val pageCount: Int get() = renderer?.pageCount ?: 0

    suspend fun getPageCount(uri: Uri): Int = withContext(Dispatchers.IO) {
        try {
            if (activeUri != uri || renderer == null) {
                close()
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext 0
                currentPfd = pfd
                renderer = PdfRenderer(pfd)
                activeUri = uri
            }
            renderer?.pageCount ?: 0
        } catch (_: Exception) {
            0
        }
    }

    suspend fun openAndRender(
        uri: Uri,
        pageIndex: Int,
        targetWidthPx: Int = 2048
    ): RenderedPage? = withContext(Dispatchers.IO) {
        try {
            if (activeUri != uri || renderer == null) {
                close()
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext null
                currentPfd = pfd
                renderer = PdfRenderer(pfd)
                activeUri = uri
            }
            val pdfRenderer = renderer ?: return@withContext null
            val safeIndex = pageIndex.coerceIn(0, (pdfRenderer.pageCount - 1).coerceAtLeast(0))
            val page = pdfRenderer.openPage(safeIndex)
            try {
                val aspect = page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)
                val bmpW = targetWidthPx.coerceIn(800, 3200)
                val bmpH = (bmpW * aspect).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                val worldBounds = RectF(0f, 0f, page.width * 2f, page.height * 2f)
                RenderedPage(bitmap, worldBounds, pdfRenderer.pageCount, safeIndex)
            } finally {
                page.close()
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun exportToPdf(
        outputName: String,
        strokes: List<Stroke>,
        pdfBitmap: Bitmap? = null,
        worldBounds: RectF? = null
    ): File = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val outputFile = File(exportDir, "$outputName.pdf")

        val pageBounds = RectF(worldBounds ?: RectF(0f, 0f, 1200f, 1600f))
        if (worldBounds == null && strokes.isNotEmpty()) {
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (s in strokes) {
                val box = s.shape.computeBoundingBox() ?: continue
                minX = minOf(minX, box.xMin)
                minY = minOf(minY, box.yMin)
                maxX = maxOf(maxX, box.xMax)
                maxY = maxOf(maxY, box.yMax)
            }
            if (minX.isFinite()) {
                val pad = 48f
                pageBounds.set(minX - pad, minY - pad, maxX + pad, maxY + pad)
            }
        }

        val pageWidth = pageBounds.width().toInt().coerceIn(595, 2400)
        val pageHeight = pageBounds.height().toInt().coerceIn(842, 3200)

        val document = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, 1).create()
        val page = document.startPage(pageInfo)
        val canvas: Canvas = page.canvas
        canvas.drawColor(if (pdfBitmap != null) Color.WHITE else Color.BLACK)

        val scale = minOf(
            pageWidth / pageBounds.width().coerceAtLeast(1f),
            pageHeight / pageBounds.height().coerceAtLeast(1f)
        )
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(-pageBounds.left, -pageBounds.top)

        if (pdfBitmap != null && !pdfBitmap.isRecycled && worldBounds != null) {
            canvas.drawBitmap(pdfBitmap, null, worldBounds, null)
        }

        val strokeRenderer = CanvasStrokeRenderer.create()
        val identity = Matrix()
        for (stroke in strokes) {
            strokeRenderer.draw(canvas, stroke, identity)
        }
        canvas.restore()

        document.finishPage(page)
        FileOutputStream(outputFile).use { fos ->
            document.writeTo(fos)
        }
        document.close()
        outputFile
    }

    fun close() {
        try { renderer?.close() } catch (_: Exception) {}
        try { currentPfd?.close() } catch (_: Exception) {}
        renderer = null
        currentPfd = null
        activeUri = null
    }
}
