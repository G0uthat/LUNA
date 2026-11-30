package com.example.data.local

import com.example.core.cloud.LumaCloudSyncBus
import com.example.core.cloud.LumaSyncedBook
import com.example.core.cloud.LumaSyncedBookmark
import com.example.core.cloud.LumaSyncedHighlight
import com.example.core.cloud.LumaSyncedPlaylist
import com.example.data.model.DrawingStroke
import com.example.data.model.OcrPageResult
import com.example.drive.DriveSecureVault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class FolioRepository(
    private val dao: FolioDao,
    private val vault: DriveSecureVault? = null
) {

    val documents: Flow<List<LibraryDocumentItem>> = dao.observeLibraryDocuments()
    val playlists: Flow<List<PlaylistEntity>> = dao.observeAllPlaylists()
    val playlistRefs: Flow<List<PlaylistDocumentCrossRef>> = dao.observeAllPlaylistRefs()
    val dictionarySources: Flow<List<DictionarySourceEntity>> = dao.observeDictionarySources()

    suspend fun ensureDefaultDictionarySources() {
        if (dao.getDictionarySourceCount() == 0) {
            dao.insertDictionarySource(
                DictionarySourceEntity(
                    name = "Wikipedia",
                    urlTemplate = "https://es.wikipedia.org/wiki/{palabra}",
                    isWikipediaApi = true,
                    isEnabled = true,
                    sortOrder = 0
                )
            )
            dao.insertDictionarySource(
                DictionarySourceEntity(
                    name = "RAE",
                    urlTemplate = "https://dle.rae.es/{palabra}",
                    isWikipediaApi = false,
                    isEnabled = true,
                    sortOrder = 1
                )
            )
            dao.insertDictionarySource(
                DictionarySourceEntity(
                    name = "WordReference",
                    urlTemplate = "https://www.wordreference.com/definicion/{palabra}",
                    isWikipediaApi = false,
                    isEnabled = true,
                    sortOrder = 2
                )
            )
        }
    }

    suspend fun getDocumentsForCoverCheck(): List<DocumentCoverCheckItem> =
        dao.getDocumentsForCoverCheck()

    suspend fun getDocumentSynopsis(id: Long): String =
        dao.getDocumentSynopsis(id).orEmpty()

    suspend fun getDocumentCount(): Int = dao.getDocumentCount()

    suspend fun getDocumentById(id: Long): DocumentEntity? = dao.getDocumentById(id)

    suspend fun insertDocument(doc: DocumentEntity): Long {
        val insertedId = dao.insertDocument(doc)
        val syncKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format)
        vault?.touchBookUpdatedAt(syncKey)
        LumaCloudSyncBus.notifyLocalMutation("document_insert")
        return insertedId
    }

    suspend fun updateDocumentCover(id: Long, coverPath: String) =
        dao.updateDocumentCover(id, coverPath)

    suspend fun updateDocumentMetadata(
        id: Long,
        title: String,
        author: String,
        genre: String,
        publisherYear: String,
        synopsis: String,
        badgeTag: String
    ) {
        val prev = dao.getDocumentById(id)
        dao.updateDocumentMetadata(id, title, author, genre, publisherYear, synopsis, badgeTag)
        val fmt = prev?.format ?: "PDF"
        vault?.touchBookUpdatedAt(LumaSyncedBook.buildSyncKey(title, fmt))
        LumaCloudSyncBus.notifyLocalMutation("document_metadata")
    }

    suspend fun updateProgress(id: Long, unit: Int, progress: Float) {
        val now = System.currentTimeMillis()
        dao.updateReadingProgress(id, unit, progress, now)
        dao.getDocumentById(id)?.let { doc ->
            vault?.touchBookUpdatedAt(LumaSyncedBook.buildSyncKey(doc.title, doc.format), now)
        }
        LumaCloudSyncBus.notifyLocalMutation("reading_progress")
    }

    suspend fun deleteDocument(id: Long) {
        val doc = dao.getDocumentById(id)
        dao.deleteDocumentById(id)
        if (doc != null) {
            vault?.recordDeletedBook(LumaSyncedBook.buildSyncKey(doc.title, doc.format))
        }
        LumaCloudSyncBus.notifyLocalMutation("document_delete")
    }

    // Playlists (Spotify-style book sagas / collections)
    suspend fun getPlaylistCount(): Int = dao.getPlaylistCount()

    suspend fun createPlaylist(name: String, description: String, accentColorHex: Long): Long {
        val trimmed = name.trim()
        val id = dao.insertPlaylist(
            PlaylistEntity(
                name = trimmed,
                description = description.trim(),
                accentColorHex = accentColorHex
            )
        )
        vault?.touchPlaylistUpdatedAt(LumaSyncedPlaylist.buildKey(trimmed))
        LumaCloudSyncBus.notifyLocalMutation("playlist_create")
        return id
    }

    suspend fun deletePlaylist(playlistId: Long) {
        val existing = dao.getPlaylistById(playlistId)
        dao.deletePlaylist(playlistId)
        if (existing != null) {
            vault?.recordDeletedPlaylist(LumaSyncedPlaylist.buildKey(existing.name))
        }
        LumaCloudSyncBus.notifyLocalMutation("playlist_delete")
    }

    suspend fun addBookToPlaylist(playlistId: Long, documentId: Long) {
        dao.addDocumentToPlaylist(PlaylistDocumentCrossRef(playlistId, documentId))
        dao.getPlaylistById(playlistId)?.let {
            vault?.touchPlaylistUpdatedAt(LumaSyncedPlaylist.buildKey(it.name))
        }
        LumaCloudSyncBus.notifyLocalMutation("playlist_add_book")
    }

    suspend fun removeBookFromPlaylist(playlistId: Long, documentId: Long) {
        dao.removeDocumentFromPlaylist(playlistId, documentId)
        dao.getPlaylistById(playlistId)?.let {
            vault?.touchPlaylistUpdatedAt(LumaSyncedPlaylist.buildKey(it.name))
        }
        LumaCloudSyncBus.notifyLocalMutation("playlist_remove_book")
    }

    // Highlights & Notes
    fun observeHighlights(documentId: Long): Flow<List<HighlightNoteEntity>> =
        dao.observeHighlights(documentId)

    suspend fun getHighlightsOnce(documentId: Long): List<HighlightNoteEntity> =
        dao.getHighlightsOnce(documentId)

    suspend fun addHighlight(highlight: HighlightNoteEntity): Long {
        val id = dao.insertHighlight(highlight)
        dao.getDocumentById(highlight.documentId)?.let { doc ->
            val hlKey = LumaSyncedHighlight.buildKey(
                bookKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                locationKey = highlight.locationKey,
                chapterIndex = highlight.chapterIndex,
                blockIndex = highlight.blockIndex,
                startChar = highlight.startChar,
                endChar = highlight.endChar
            )
            vault?.touchHighlightUpdatedAt(hlKey, highlight.createdAt)
        }
        LumaCloudSyncBus.notifyLocalMutation("highlight_add")
        return id
    }

    suspend fun updateHighlightNote(id: Long, noteText: String, colorArgb: Long) {
        dao.updateHighlightNote(id, noteText, colorArgb)
        dao.getHighlightById(id)?.let { hl ->
            dao.getDocumentById(hl.documentId)?.let { doc ->
                val hlKey = LumaSyncedHighlight.buildKey(
                    bookKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                    locationKey = hl.locationKey,
                    chapterIndex = hl.chapterIndex,
                    blockIndex = hl.blockIndex,
                    startChar = hl.startChar,
                    endChar = hl.endChar
                )
                vault?.touchHighlightUpdatedAt(hlKey)
            }
        }
        LumaCloudSyncBus.notifyLocalMutation("highlight_update")
    }

    suspend fun deleteHighlight(id: Long) {
        val existing = dao.getHighlightById(id)
        dao.deleteHighlight(id)
        if (existing != null) {
            dao.getDocumentById(existing.documentId)?.let { doc ->
                val hlKey = LumaSyncedHighlight.buildKey(
                    bookKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                    locationKey = existing.locationKey,
                    chapterIndex = existing.chapterIndex,
                    blockIndex = existing.blockIndex,
                    startChar = existing.startChar,
                    endChar = existing.endChar
                )
                vault?.recordDeletedHighlight(hlKey)
            }
        }
        LumaCloudSyncBus.notifyLocalMutation("highlight_delete")
    }

    // Bookmarks
    fun observeBookmarks(documentId: Long): Flow<List<BookmarkEntity>> =
        dao.observeBookmarks(documentId)

    suspend fun addBookmark(bookmark: BookmarkEntity): Long {
        val id = dao.insertBookmark(bookmark)
        LumaCloudSyncBus.notifyLocalMutation("bookmark_add")
        return id
    }

    suspend fun deleteBookmark(id: Long) {
        val existing = dao.getBookmarkById(id)
        dao.deleteBookmark(id)
        if (existing != null) {
            dao.getDocumentById(existing.documentId)?.let { doc ->
                val key = LumaSyncedBookmark.buildKey(
                    LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                    existing.locationKey
                )
                vault?.recordDeletedBookmark(key)
            }
        }
        LumaCloudSyncBus.notifyLocalMutation("bookmark_delete")
    }

    suspend fun deleteBookmarkByLocation(documentId: Long, locationKey: String) {
        dao.deleteBookmarkByLocation(documentId, locationKey)
        dao.getDocumentById(documentId)?.let { doc ->
            val key = LumaSyncedBookmark.buildKey(
                LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                locationKey
            )
            vault?.recordDeletedBookmark(key)
        }
        LumaCloudSyncBus.notifyLocalMutation("bookmark_delete")
    }

    // Drawings
    fun observeDrawingsMap(documentId: Long): Flow<Map<String, List<DrawingStroke>>> =
        dao.observeDrawingLayers(documentId).map { list ->
            list.associate { it.locationKey to JsonConverters.jsonToStrokes(it.strokesJson) }
        }

    suspend fun getDrawingsMapOnce(documentId: Long): Map<String, List<DrawingStroke>> =
        dao.getDrawingLayersOnce(documentId)
            .associate { it.locationKey to JsonConverters.jsonToStrokes(it.strokesJson) }

    suspend fun saveStrokes(documentId: Long, locationKey: String, strokes: List<DrawingStroke>) {
        if (strokes.isEmpty()) {
            dao.deleteDrawingLayer(documentId, locationKey)
        } else {
            dao.upsertDrawingLayer(
                DrawingLayerEntity(
                    documentId = documentId,
                    locationKey = locationKey,
                    strokesJson = JsonConverters.strokesToJson(strokes)
                )
            )
        }
    }

    // OCR Cache
    fun observeOcrPagesMap(documentId: Long): Flow<Map<Int, OcrPageResult>> =
        dao.observeOcrPages(documentId).map { entities ->
            entities.mapNotNull { entity ->
                JsonConverters.jsonToOcrPage(entity.ocrJson)?.let { entity.pageIndex to it }
            }.toMap()
        }

    suspend fun getOcrPagesMapOnce(documentId: Long): Map<Int, OcrPageResult> =
        dao.getOcrPagesOnce(documentId).mapNotNull { entity ->
            JsonConverters.jsonToOcrPage(entity.ocrJson)?.let { entity.pageIndex to it }
        }.toMap()

    suspend fun saveOcrPage(documentId: Long, result: OcrPageResult) {
        dao.upsertOcrPage(
            OcrPageCacheEntity(
                documentId = documentId,
                pageIndex = result.pageIndex,
                ocrJson = JsonConverters.ocrPageToJson(result)
            )
        )
    }

    // Dictionary Sources
    suspend fun addDictionarySource(name: String, urlTemplate: String) {
        val count = dao.getDictionarySourceCount()
        dao.insertDictionarySource(
            DictionarySourceEntity(
                name = name.trim(),
                urlTemplate = urlTemplate.trim(),
                isWikipediaApi = false,
                isEnabled = true,
                sortOrder = count
            )
        )
    }

    suspend fun toggleDictionarySource(source: DictionarySourceEntity) {
        dao.updateDictionarySource(source.copy(isEnabled = !source.isEnabled))
    }

    suspend fun deleteDictionarySource(id: Long) = dao.deleteDictionarySource(id)
}
