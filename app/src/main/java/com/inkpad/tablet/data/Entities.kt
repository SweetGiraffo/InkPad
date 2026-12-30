package com.inkpad.tablet.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Pen/brush styles serialized per stroke alongside raw (x, y, t, pressure, tilt, orientation).
 */
enum class BrushKind(val key: String) {
    BALLPOINT("ballpoint"),
    FOUNTAIN("fountain"),
    CALLIGRAPHY("calligraphy"),
    HIGHLIGHTER("highlighter");

    companion object {
        fun fromKey(key: String): BrushKind = entries.firstOrNull { it.key == key } ?: BALLPOINT
    }
}

/**
 * Subtle dark AMOLED paper templates rendered procedurally beneath ink.
 */
enum class PaperTemplate(val id: Int, val label: String) {
    BLANK(0, "Blank"),
    RULED(1, "Ruled"),
    DOT_GRID(2, "Dot"),
    SQUARE_GRID(3, "Grid"),
    CORNELL(4, "Cornell");

    companion object {
        fun fromId(id: Int): PaperTemplate = entries.firstOrNull { it.id == id } ?: DOT_GRID
    }
}

/**
 * Discrete page sizing or continuous vertical infinite scroll.
 */
enum class PageLayoutMode(val id: Int, val label: String, val widthRatio: Float, val heightRatio: Float) {
    CONTINUOUS(0, "Scroll", 0f, 0f),
    A4(1, "A4", 1200f, 1697f),
    LETTER(2, "Letter", 1200f, 1553f),
    WIDE_16_10(3, "16:10", 1600f, 1000f);

    companion object {
        fun fromId(id: Int): PageLayoutMode = entries.firstOrNull { it.id == id } ?: CONTINUOUS
    }
}

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "notebooks",
    indices = [Index(value = ["folder_id"])]
)
data class NotebookEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "folder_id") val folderId: Long? = null,
    val title: String,
    @ColumnInfo(name = "template_id") val templateId: Int = PaperTemplate.DOT_GRID.id,
    @ColumnInfo(name = "layout_mode_id") val layoutModeId: Int = PageLayoutMode.CONTINUOUS.id,
    @ColumnInfo(name = "pdf_uri") val pdfUri: String? = null,
    @ColumnInfo(name = "pdf_page_count") val pdfPageCount: Int = 0,
    @ColumnInfo(name = "thumbnail_path") val thumbnailPath: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "pages",
    indices = [Index(value = ["notebook_id"])]
)
data class PageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "notebook_id") val notebookId: Long,
    @ColumnInfo(name = "page_index") val pageIndex: Int = 0,
    @ColumnInfo(name = "pdf_page_index") val pdfPageIndex: Int = -1,
    @ColumnInfo(name = "template_id") val templateId: Int = PaperTemplate.DOT_GRID.id,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Vector stroke persisted as raw StrokeInputBatch byte array (x, y, t, pressure, tilt, orientation)
 * plus brush metadata (kind, color, size, nib angle) and bounding box for spatial indexing.
 */
@Entity(
    tableName = "strokes",
    indices = [
        Index(value = ["page_id"]),
        Index(value = ["page_id", "min_x", "max_x", "min_y", "max_y"])
    ]
)
data class StrokeEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "page_id") val pageId: Long,
    @ColumnInfo(name = "input_batch_bytes", typeAffinity = ColumnInfo.BLOB)
    val inputBatchBytes: ByteArray,
    @ColumnInfo(name = "brush_kind") val brushKind: String,
    @ColumnInfo(name = "brush_color_argb") val brushColorArgb: Int,
    @ColumnInfo(name = "brush_size") val brushSize: Float,
    @ColumnInfo(name = "brush_epsilon") val brushEpsilon: Float = 0.1f,
    @ColumnInfo(name = "nib_angle_deg") val nibAngleDeg: Float = 35f,
    @ColumnInfo(name = "z_layer") val zLayer: Int = 1, // 0 = highlighter (lower), 1 = ink (upper)
    @ColumnInfo(name = "min_x") val minX: Float,
    @ColumnInfo(name = "min_y") val minY: Float,
    @ColumnInfo(name = "max_x") val maxX: Float,
    @ColumnInfo(name = "max_y") val maxY: Float,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StrokeEntity) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}
