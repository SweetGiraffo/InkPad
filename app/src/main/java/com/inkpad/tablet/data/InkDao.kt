package com.inkpad.tablet.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface FolderDao {
    @Query("SELECT * FROM folders ORDER BY name ASC")
    suspend fun getAllFolders(): List<FolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(folder: FolderEntity): Long

    @Query("DELETE FROM folders WHERE id = :folderId")
    suspend fun delete(folderId: Long)
}

@Dao
interface NotebookDao {
    @Query("SELECT * FROM notebooks WHERE (:folderId IS NULL AND folder_id IS NULL) OR folder_id = :folderId ORDER BY updated_at DESC")
    suspend fun getNotebooksInFolder(folderId: Long?): List<NotebookEntity>

    @Query("SELECT * FROM notebooks ORDER BY updated_at DESC")
    suspend fun getAllNotebooks(): List<NotebookEntity>

    @Query("SELECT * FROM notebooks WHERE id = :id LIMIT 1")
    suspend fun getNotebook(id: Long): NotebookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(notebook: NotebookEntity): Long

    @Query("UPDATE notebooks SET updated_at = :timestamp WHERE id = :id")
    suspend fun touch(id: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE notebooks SET thumbnail_path = :path, updated_at = :timestamp WHERE id = :id")
    suspend fun updateThumbnail(id: Long, path: String, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE notebooks SET template_id = :templateId, updated_at = :timestamp WHERE id = :id")
    suspend fun updateTemplate(id: Long, templateId: Int, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE notebooks SET layout_mode_id = :layoutModeId, updated_at = :timestamp WHERE id = :id")
    suspend fun updateLayoutMode(id: Long, layoutModeId: Int, timestamp: Long = System.currentTimeMillis())

    @Query("DELETE FROM notebooks WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface PageDao {
    @Query("SELECT * FROM pages WHERE notebook_id = :notebookId ORDER BY page_index ASC")
    suspend fun getPagesForNotebook(notebookId: Long): List<PageEntity>

    @Query("SELECT * FROM pages WHERE id = :pageId LIMIT 1")
    suspend fun getPage(pageId: Long): PageEntity?

    @Query("SELECT * FROM pages WHERE notebook_id = :notebookId AND pdf_page_index = :pdfPageIndex LIMIT 1")
    suspend fun getPdfPage(notebookId: Long, pdfPageIndex: Int): PageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(page: PageEntity): Long

    @Query("UPDATE pages SET template_id = :templateId, updated_at = :timestamp WHERE id = :pageId")
    suspend fun updateTemplate(pageId: Long, templateId: Int, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE pages SET updated_at = :timestamp WHERE id = :pageId")
    suspend fun touchPage(pageId: Long, timestamp: Long = System.currentTimeMillis())

    @Query("DELETE FROM pages WHERE notebook_id = :notebookId")
    suspend fun deleteAllForNotebook(notebookId: Long)
}

@Dao
interface StrokeDao {
    @Query("SELECT * FROM strokes WHERE page_id = :pageId AND is_deleted = 0 ORDER BY z_layer ASC, created_at ASC")
    suspend fun getActiveStrokes(pageId: Long): List<StrokeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(stroke: StrokeEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(strokes: List<StrokeEntity>)

    @Query("UPDATE strokes SET is_deleted = 1 WHERE id IN (:ids)")
    suspend fun softDelete(ids: List<String>)

    @Query("UPDATE strokes SET is_deleted = 0 WHERE id IN (:ids)")
    suspend fun restore(ids: List<String>)

    @Query("DELETE FROM strokes WHERE page_id IN (SELECT id FROM pages WHERE notebook_id = :notebookId)")
    suspend fun deleteAllForNotebook(notebookId: Long)
}
