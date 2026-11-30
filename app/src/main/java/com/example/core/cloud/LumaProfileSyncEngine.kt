package com.example.core.cloud

import android.content.Context
import android.util.Log
import com.example.data.local.BookmarkEntity
import com.example.data.local.DocumentEntity
import com.example.data.local.FolioDatabase
import com.example.data.local.HighlightNoteEntity
import com.example.data.local.PlaylistDocumentCrossRef
import com.example.data.local.PlaylistEntity
import com.example.data.local.PreferencesRepository
import com.example.drive.DriveApiException
import com.example.drive.DriveFileEntity
import com.example.drive.DriveFileKind
import com.example.drive.DriveFileSyncStatus
import com.example.drive.DriveRepository
import com.example.drive.LumaDriveWorkspaceState
import com.example.notebook.data.NotebookPreferencesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class LumaProfileSyncOutcome(
    val mergedProfile: LumaCloudProfile,
    val syncedAtMs: Long,
    val downloadedRemote: Boolean,
    val uploadedFilesCount: Int
)

/**
 * Orchestrates full cross-device sync via `luma-profile.json` in Google Drive (`appDataFolder` + `LUMA/`):
 * 1. Pulls remote `luma-profile.json` BEFORE writing anything so a fresh device never overwrites PC data.
 * 2. Merges devices (max 5), books/documents metadata, highest/newest reading progress, bookmarks,
 *    highlights & notes, playlists/series, notebooks, favorites, favorite fonts, and non-secret settings.
 * 3. Uploads heavy binary books/notebooks individually to `LUMA/Libros/` and `LUMA/Cuadernos/`, storing
 *    only `driveFileId` references inside `luma-profile.json`, and downloads them on demand.
 */
class LumaProfileSyncEngine(
    private val appContext: Context,
    private val driveRepo: DriveRepository
) {
    private val syncMutex = Mutex()
    private val db = FolioDatabase.getInstance(appContext)
    private val folioDao = db.folioDao()
    private val notebookDao = db.notebookDao()
    private val driveDao = db.driveDao()
    private val vault = driveRepo.vault
    private val prefsRepo = PreferencesRepository.getInstance(appContext)
    private val notebookPrefsStore by lazy { NotebookPreferencesStore(appContext) }

    // In-memory cache of last merged remote profile so on-demand book downloads restore annotations immediately
    private val lastSyncedBooksByKey = ConcurrentHashMap<String, LumaSyncedBook>()
    private val lastSyncedBookmarksByBook = ConcurrentHashMap<String, List<LumaSyncedBookmark>>()
    private val lastSyncedHighlightsByBook = ConcurrentHashMap<String, List<LumaSyncedHighlight>>()
    private val lastSyncedPlaylists = ConcurrentHashMap<String, LumaSyncedPlaylist>()

    suspend fun pullFirstThenMergeAndPush(
        userId: String,
        displayName: String,
        displayNameUpdatedAtMs: Long,
        defaultProvider: String,
        defaultProviderUpdatedAtMs: Long,
        autoSaveEnabled: Boolean,
        autoSaveUpdatedAtMs: Long,
        currentDevice: CloudDeviceInfo,
        cachedDevices: List<CloudDeviceInfo>,
        reason: String,
        uploadLargeFiles: Boolean = true,
        touchLastActive: Boolean = true
    ): Result<LumaProfileSyncOutcome> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val now = System.currentTimeMillis()
            Log.i(
                TAG,
                "[$reason] Starting luma-profile.json sync: device=${currentDevice.deviceName} (${currentDevice.deviceId})"
            )

            if (!vault.authSnapshot.value.isSignedIn) {
                return@withLock Result.failure(
                    DriveApiException(401, "Inicia sesión con Google para sincronizar tus datos.", isAuthError = true)
                )
            }
            if (!driveRepo.isOnline.value) {
                return@withLock Result.failure(
                    DriveApiException(0, "Sin conexión a internet. Los cambios quedan pendientes.", isOffline = true)
                )
            }

            try {
                // Step 1: Ensure valid OAuth access token (refreshing cleanly if near expiry)
                val accessToken = driveRepo.authManager.getValidAccessToken()
                if (accessToken.isNullOrBlank()) {
                    Log.w(TAG, "[$reason] Unable to obtain valid OAuth access token.")
                    return@withLock Result.failure(
                        DriveApiException(401, "Tu sesión de Google expiró. Inicia sesión de nuevo.", isAuthError = true)
                    )
                }

                // Ensure LUMA/ workspace exists or is reused (no duplicates)
                val ws = driveRepo.ensureLumaWorkspaceProvisioned(forceRefresh = false).getOrNull()
                    ?: vault.getWorkspaceSnapshot()

                // Step 2: PULL FIRST from appDataFolder/luma-profile.json and optional LUMA/luma-profile.json
                val pulled = pullRemoteProfiles(ws)
                Log.i(
                    TAG,
                    "[$reason] Remote pull complete: found=${pulled != null}, remoteDevices=${pulled?.devices?.size ?: 0}, remoteBooks=${pulled?.books?.size ?: 0}"
                )

                // Step 3: Build local snapshot with refreshed current device
                val refreshedCurrentDevice = if (touchLastActive) {
                    currentDevice.copy(lastActiveAtMs = now, isCurrentDevice = true)
                } else {
                    currentDevice.copy(isCurrentDevice = true)
                }
                val localProfile = buildLocalProfileSnapshot(
                    userId = userId,
                    displayName = displayName,
                    displayNameUpdatedAtMs = displayNameUpdatedAtMs,
                    defaultProvider = defaultProvider,
                    defaultProviderUpdatedAtMs = defaultProviderUpdatedAtMs,
                    autoSaveEnabled = autoSaveEnabled,
                    autoSaveUpdatedAtMs = autoSaveUpdatedAtMs,
                    currentDevice = refreshedCurrentDevice,
                    cachedDevices = cachedDevices,
                    now = now
                )

                // Step 4: Merge remote + local per item without blindly overwriting
                val mergedBeforeUpload = if (pulled != null) {
                    LumaCloudProfile.merge(localProfile, pulled)
                } else {
                    localProfile
                }

                // Ensure current device stays registered & refreshed unless explicitly beyond limit
                val ensuredDevices = ensureDeviceRegistered(
                    devices = mergedBeforeUpload.devices,
                    currentDevice = refreshedCurrentDevice,
                    removedDevices = mergedBeforeUpload.removedDevices
                )
                val mergedProfile = mergedBeforeUpload.copy(
                    devices = ensuredDevices,
                    updatedAtMs = now
                )

                Log.i(
                    TAG,
                    "[$reason] Merged profile: devices=${mergedProfile.devices.joinToString { "${it.deviceName}(${it.deviceId})" }}, " +
                        "books=${mergedProfile.books.size}, bookmarks=${mergedProfile.bookmarks.size}, " +
                        "highlights=${mergedProfile.highlights.size}, playlists=${mergedProfile.playlists.size}, notebooks=${mergedProfile.notebooks.size}"
                )

                // Step 5: Apply merged profile to local Room DB & Preferences (suppressing echo mutations)
                LumaCloudSyncBus.runWithoutEcho {
                    applyMergedProfileToLocal(mergedProfile, ws, now)
                }

                // Step 6: Optionally upload local large books/notebooks lacking driveFileId so other devices can download them
                var uploadedCount = 0
                val finalProfile = if (uploadLargeFiles && ws.isProvisioned) {
                    val (updatedProfile, count) = syncUnlinkedLargeFiles(mergedProfile, ws)
                    uploadedCount = count
                    updatedProfile
                } else {
                    mergedProfile
                }

                // Cache merged structures for instant restoration upon on-demand file download
                cacheMergedLookups(finalProfile)

                // Step 7: Persist merged luma-profile.json to appDataFolder (+ mirror to LUMA/)
                val jsonPayload = finalProfile.toJson()
                val appDataRemote = driveRepo.apiClient.upsertJsonFile(
                    name = CloudPublicConfig.LUMA_PROFILE_FILE_NAME,
                    parentId = "appDataFolder",
                    lumaRole = ROLE_PROFILE,
                    jsonContent = jsonPayload,
                    existingFileId = vault.getAppDataProfileFileId().takeIf { it.isNotBlank() },
                    spaces = "appDataFolder"
                )
                vault.setAppDataProfileFileId(appDataRemote.id)
                Log.i(TAG, "[$reason] Saved luma-profile.json to appDataFolder (fileId=${appDataRemote.id})")

                if (ws.rootFolderId.isNotBlank()) {
                    runCatching {
                        val wsRemote = driveRepo.apiClient.upsertJsonFile(
                            name = CloudPublicConfig.LUMA_PROFILE_FILE_NAME,
                            parentId = ws.rootFolderId,
                            lumaRole = ROLE_PROFILE,
                            jsonContent = jsonPayload,
                            existingFileId = vault.getWorkspaceProfileFileId().takeIf { it.isNotBlank() },
                            spaces = "drive"
                        )
                        vault.setWorkspaceProfileFileId(wsRemote.id)
                        Log.i(TAG, "[$reason] Mirrored luma-profile.json to LUMA/ (fileId=${wsRemote.id})")
                    }.onFailure { err ->
                        Log.w(TAG, "[$reason] Non-fatal mirror to LUMA/ failed: ${err.message}")
                    }
                }

                val finishedAt = System.currentTimeMillis()
                vault.setLastProfileSyncedAtMs(finishedAt)
                Result.success(
                    LumaProfileSyncOutcome(
                        mergedProfile = finalProfile,
                        syncedAtMs = finishedAt,
                        downloadedRemote = pulled != null,
                        uploadedFilesCount = uploadedCount
                    )
                )
            } catch (e: DriveApiException) {
                Log.e(TAG, "[$reason] Profile sync DriveApiException (${e.httpCode}): ${e.userMessage}", e)
                Result.failure(e)
            } catch (t: Throwable) {
                Log.e(TAG, "[$reason] Profile sync unexpected error: ${t.message}", t)
                Result.failure(t)
            }
        }
    }

    /**
     * Called automatically by [DriveRepository] right after downloading & importing a remote book
     * into Room so its remote reading progress, bookmarks, notes/highlights, favorites, and playlist
     * memberships are applied immediately without waiting for another full sync pass.
     */
    suspend fun applySyncedBookStateToLocal(documentId: Long) = withContext(Dispatchers.IO) {
        val doc = folioDao.getDocumentById(documentId) ?: return@withContext
        val syncKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format)
        val syncedBook = lastSyncedBooksByKey[syncKey]
        val syncedBookmarks = lastSyncedBookmarksByBook[syncKey].orEmpty()
        val syncedHighlights = lastSyncedHighlightsByBook[syncKey].orEmpty()

        LumaCloudSyncBus.runWithoutEcho {
            if (syncedBook != null && syncedBook.deletedAt <= syncedBook.updatedAt) {
                val (bestProg, bestUnit, bestTs) = resolveReadingProgress(
                    localProgress = doc.progressPercent,
                    localUnit = doc.currentUnit,
                    localUpdatedAt = doc.lastOpenedAt,
                    remoteProgress = syncedBook.progressPercent,
                    remoteUnit = syncedBook.currentUnit,
                    remoteUpdatedAt = syncedBook.updatedAt
                )
                folioDao.updateReadingProgress(
                    id = doc.id,
                    unit = bestUnit.coerceIn(0, doc.totalUnits.coerceAtLeast(1)),
                    progress = bestProg,
                    timestamp = maxOf(doc.lastOpenedAt, bestTs)
                )
                if (syncedBook.synopsis.isNotBlank() && doc.synopsis.isBlank()) {
                    folioDao.updateDocumentMetadata(
                        id = doc.id,
                        title = doc.title,
                        author = syncedBook.author.ifBlank { doc.author },
                        genre = syncedBook.genre.ifBlank { doc.genre },
                        publisherYear = syncedBook.publisherYear.ifBlank { doc.publisherYear },
                        synopsis = syncedBook.synopsis,
                        badgeTag = syncedBook.badgeTag.ifBlank { doc.badgeTag }
                    )
                }
            }

            val existingBookmarks = folioDao.observeBookmarks(doc.id).first()
                .associateBy { it.locationKey }
            for (bm in syncedBookmarks) {
                if (bm.deletedAt <= bm.updatedAt && bm.locationKey !in existingBookmarks) {
                    folioDao.insertBookmark(
                        BookmarkEntity(
                            documentId = doc.id,
                            locationKey = bm.locationKey,
                            unitIndex = bm.unitIndex,
                            label = bm.label,
                            createdAt = bm.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                    )
                }
            }

            val existingHighlights = folioDao.getHighlightsOnce(doc.id)
                .associateBy {
                    LumaSyncedHighlight.buildKey(
                        syncKey, it.locationKey, it.chapterIndex, it.blockIndex, it.startChar, it.endChar
                    )
                }
            for (hl in syncedHighlights) {
                if (hl.deletedAt <= hl.updatedAt && hl.key !in existingHighlights) {
                    folioDao.insertHighlight(
                        HighlightNoteEntity(
                            documentId = doc.id,
                            locationKey = hl.locationKey,
                            chapterIndex = hl.chapterIndex,
                            blockIndex = hl.blockIndex,
                            startChar = hl.startChar,
                            endChar = hl.endChar,
                            quotedText = hl.quotedText,
                            colorArgb = hl.colorArgb,
                            noteText = hl.noteText,
                            createdAt = hl.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                    )
                }
            }

            val playlistsByName = folioDao.getAllPlaylistsOnce()
                .associateBy { LumaSyncedPlaylist.buildKey(it.name) }
            for (pl in lastSyncedPlaylists.values) {
                if (pl.deletedAt <= pl.updatedAt && syncKey in pl.memberBookKeys) {
                    val target = playlistsByName[pl.key] ?: continue
                    folioDao.addDocumentToPlaylist(PlaylistDocumentCrossRef(target.id, doc.id))
                }
            }
        }
        Log.i(TAG, "Applied cached remote reading state to downloaded book '${doc.title}' (id=$documentId)")
    }

    private suspend fun pullRemoteProfiles(ws: LumaDriveWorkspaceState): LumaCloudProfile? {
        var appDataProfile: LumaCloudProfile? = null
        val appDataExistingId = vault.getAppDataProfileFileId().takeIf { it.isNotBlank() }
        val appDataMeta = if (appDataExistingId != null && driveRepo.apiClient.itemExistsAndNotTrashed(appDataExistingId)) {
            null to appDataExistingId
        } else {
            val found = driveRepo.apiClient.findItemInParent(
                parentId = "appDataFolder",
                name = CloudPublicConfig.LUMA_PROFILE_FILE_NAME,
                mimeType = "application/json",
                lumaRole = ROLE_PROFILE,
                spaces = "appDataFolder"
            )
            found to (found?.id ?: "")
        }
        val resolvedAppDataId = appDataMeta.second
        if (resolvedAppDataId.isNotBlank()) {
            vault.setAppDataProfileFileId(resolvedAppDataId)
            val raw = runCatching { driveRepo.apiClient.readSmallTextFile(resolvedAppDataId) }.getOrNull()
            if (!raw.isNullOrBlank()) {
                appDataProfile = LumaCloudProfile.fromJson(raw)
                Log.d(TAG, "Read appDataFolder/luma-profile.json (${raw.length} chars, parsed=${appDataProfile != null})")
            }
        }

        var wsProfile: LumaCloudProfile? = null
        if (ws.rootFolderId.isNotBlank()) {
            val wsExistingId = vault.getWorkspaceProfileFileId().takeIf { it.isNotBlank() }
            val resolvedWsId = if (wsExistingId != null && driveRepo.apiClient.itemExistsAndNotTrashed(wsExistingId)) {
                wsExistingId
            } else {
                driveRepo.apiClient.findItemInParent(
                    parentId = ws.rootFolderId,
                    name = CloudPublicConfig.LUMA_PROFILE_FILE_NAME,
                    mimeType = "application/json",
                    lumaRole = ROLE_PROFILE,
                    spaces = "drive"
                )?.id.orEmpty()
            }
            if (resolvedWsId.isNotBlank()) {
                vault.setWorkspaceProfileFileId(resolvedWsId)
                val raw = runCatching { driveRepo.apiClient.readSmallTextFile(resolvedWsId) }.getOrNull()
                if (!raw.isNullOrBlank()) {
                    wsProfile = LumaCloudProfile.fromJson(raw)
                    Log.d(TAG, "Read LUMA/luma-profile.json (${raw.length} chars, parsed=${wsProfile != null})")
                }
            }
        }

        return when {
            appDataProfile != null && wsProfile != null -> LumaCloudProfile.merge(wsProfile, appDataProfile)
            appDataProfile != null -> appDataProfile
            else -> wsProfile
        }
    }

    private suspend fun buildLocalProfileSnapshot(
        userId: String,
        displayName: String,
        displayNameUpdatedAtMs: Long,
        defaultProvider: String,
        defaultProviderUpdatedAtMs: Long,
        autoSaveEnabled: Boolean,
        autoSaveUpdatedAtMs: Long,
        currentDevice: CloudDeviceInfo,
        cachedDevices: List<CloudDeviceInfo>,
        now: Long
    ): LumaCloudProfile {
        val docs = folioDao.getAllDocumentsOnce()
        val docsById = docs.associateBy { it.id }
        val driveFiles = driveDao.getAllFilesOnce()
        val driveByDocId = driveFiles.filter { it.linkedDocumentId > 0L }.associateBy { it.linkedDocumentId }
        val driveByNotebookId = driveFiles.filter { it.linkedNotebookId > 0L }.associateBy { it.linkedNotebookId }

        val bookUpdatedMap = vault.getBookUpdatedAtMap()
        val deletedBooksMap = vault.getDeletedBooks()
        val favBooksMap = vault.getFavoriteBooksMap()

        val syncedBooks = ArrayList<LumaSyncedBook>(docs.size + deletedBooksMap.size)
        val seenBookKeys = HashSet<String>()
        for (doc in docs) {
            val syncKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format)
            seenBookKeys.add(syncKey)
            val linkedDrive = driveByDocId[doc.id]
            val localFile = File(doc.filePath)
            val fileSize = linkedDrive?.sizeBytes?.takeIf { it > 0L }
                ?: if (localFile.exists()) localFile.length() else 0L
            val updatedAt = maxOf(
                bookUpdatedMap[syncKey] ?: 0L,
                doc.lastOpenedAt,
                doc.addedAt
            )
            syncedBooks.add(
                LumaSyncedBook(
                    syncKey = syncKey,
                    title = doc.title,
                    author = doc.author,
                    format = doc.format,
                    totalUnits = doc.totalUnits.coerceAtLeast(1),
                    currentUnit = doc.currentUnit.coerceAtLeast(0),
                    progressPercent = doc.progressPercent.coerceIn(0f, 1f),
                    totalWords = doc.totalWords,
                    coverColorHex = doc.coverColorHex,
                    badgeTag = doc.badgeTag,
                    genre = doc.genre,
                    publisherYear = doc.publisherYear,
                    synopsis = doc.synopsis,
                    isFavorite = favBooksMap[syncKey]?.first ?: false,
                    driveFileId = linkedDrive?.driveFileId.orEmpty(),
                    fileSizeBytes = fileSize,
                    lastOpenedAt = doc.lastOpenedAt,
                    addedAt = doc.addedAt,
                    updatedAt = updatedAt,
                    deletedAt = 0L
                )
            )
        }
        for ((deletedKey, deletedAt) in deletedBooksMap) {
            if (deletedKey !in seenBookKeys && deletedAt > 0L) {
                syncedBooks.add(
                    LumaSyncedBook(
                        syncKey = deletedKey,
                        title = deletedKey.substringBefore("::"),
                        format = deletedKey.substringAfter("::", "PDF"),
                        updatedAt = 0L,
                        deletedAt = deletedAt
                    )
                )
            }
        }

        // Bookmarks
        val bookmarks = folioDao.getAllBookmarksOnce()
        val deletedBookmarksMap = vault.getDeletedBookmarks()
        val syncedBookmarks = ArrayList<LumaSyncedBookmark>(bookmarks.size + deletedBookmarksMap.size)
        val seenBookmarkKeys = HashSet<String>()
        for (bm in bookmarks) {
            val doc = docsById[bm.documentId] ?: continue
            val bookKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format)
            val bmKey = LumaSyncedBookmark.buildKey(bookKey, bm.locationKey)
            seenBookmarkKeys.add(bmKey)
            syncedBookmarks.add(
                LumaSyncedBookmark(
                    key = bmKey,
                    bookKey = bookKey,
                    locationKey = bm.locationKey,
                    unitIndex = bm.unitIndex,
                    label = bm.label,
                    createdAt = bm.createdAt,
                    updatedAt = bm.createdAt
                )
            )
        }
        for ((delKey, delTs) in deletedBookmarksMap) {
            if (delKey !in seenBookmarkKeys && delTs > 0L) {
                val bookKey = delKey.substringBefore('|')
                val loc = delKey.substringAfter('|', "")
                if (bookKey.isNotBlank() && loc.isNotBlank()) {
                    syncedBookmarks.add(
                        LumaSyncedBookmark(
                            key = delKey,
                            bookKey = bookKey,
                            locationKey = loc,
                            unitIndex = 0,
                            label = "",
                            createdAt = 0L,
                            updatedAt = 0L,
                            deletedAt = delTs
                        )
                    )
                }
            }
        }

        // Highlights & Notes
        val highlights = folioDao.getAllHighlightsOnce()
        val hlUpdatedMap = vault.getHighlightUpdatedAtMap()
        val deletedHlMap = vault.getDeletedHighlights()
        val syncedHighlights = ArrayList<LumaSyncedHighlight>(highlights.size + deletedHlMap.size)
        val seenHlKeys = HashSet<String>()
        for (hl in highlights) {
            val doc = docsById[hl.documentId] ?: continue
            val bookKey = LumaSyncedBook.buildSyncKey(doc.title, doc.format)
            val hlKey = LumaSyncedHighlight.buildKey(
                bookKey = bookKey,
                locationKey = hl.locationKey,
                chapterIndex = hl.chapterIndex,
                blockIndex = hl.blockIndex,
                startChar = hl.startChar,
                endChar = hl.endChar
            )
            seenHlKeys.add(hlKey)
            syncedHighlights.add(
                LumaSyncedHighlight(
                    key = hlKey,
                    bookKey = bookKey,
                    locationKey = hl.locationKey,
                    chapterIndex = hl.chapterIndex,
                    blockIndex = hl.blockIndex,
                    startChar = hl.startChar,
                    endChar = hl.endChar,
                    quotedText = hl.quotedText,
                    colorArgb = hl.colorArgb,
                    noteText = hl.noteText,
                    createdAt = hl.createdAt,
                    updatedAt = maxOf(hl.createdAt, hlUpdatedMap[hlKey] ?: 0L)
                )
            )
        }
        for ((delKey, delTs) in deletedHlMap) {
            if (delKey !in seenHlKeys && delTs > 0L) {
                val bookKey = delKey.substringBefore('|')
                if (bookKey.isNotBlank()) {
                    syncedHighlights.add(
                        LumaSyncedHighlight(
                            key = delKey,
                            bookKey = bookKey,
                            locationKey = "",
                            chapterIndex = 0,
                            blockIndex = 0,
                            startChar = 0,
                            endChar = 0,
                            quotedText = "",
                            colorArgb = 0x66FACC15L,
                            noteText = "",
                            createdAt = 0L,
                            updatedAt = 0L,
                            deletedAt = delTs
                        )
                    )
                }
            }
        }

        // Playlists / Collections
        val playlists = folioDao.getAllPlaylistsOnce()
        val playlistRefs = folioDao.getAllPlaylistRefsOnce()
        val plUpdatedMap = vault.getPlaylistUpdatedAtMap()
        val deletedPlMap = vault.getDeletedPlaylists()
        val syncedPlaylists = ArrayList<LumaSyncedPlaylist>(playlists.size + deletedPlMap.size)
        val seenPlKeys = HashSet<String>()
        for (pl in playlists) {
            val plKey = LumaSyncedPlaylist.buildKey(pl.name)
            seenPlKeys.add(plKey)
            val memberKeys = playlistRefs
                .filter { it.playlistId == pl.id }
                .mapNotNull { docsById[it.documentId] }
                .map { LumaSyncedBook.buildSyncKey(it.title, it.format) }
                .distinct()
            val refMaxTs = playlistRefs.filter { it.playlistId == pl.id }.maxOfOrNull { it.addedAt } ?: 0L
            syncedPlaylists.add(
                LumaSyncedPlaylist(
                    key = plKey,
                    name = pl.name,
                    description = pl.description,
                    accentColorHex = pl.accentColorHex,
                    memberBookKeys = memberKeys,
                    createdAt = pl.createdAt,
                    updatedAt = maxOf(pl.createdAt, refMaxTs, plUpdatedMap[plKey] ?: 0L)
                )
            )
        }
        for ((delKey, delTs) in deletedPlMap) {
            if (delKey !in seenPlKeys && delTs > 0L) {
                syncedPlaylists.add(
                    LumaSyncedPlaylist(
                        key = delKey,
                        name = delKey,
                        updatedAt = 0L,
                        deletedAt = delTs
                    )
                )
            }
        }

        // Notebooks
        val notebooks = notebookDao.getAllNotebooksOnce()
        val deletedNbMap = vault.getDeletedNotebooks()
        val syncedNotebooks = ArrayList<LumaSyncedNotebook>(notebooks.size + deletedNbMap.size)
        val seenNbKeys = HashSet<String>()
        for (nb in notebooks) {
            val nbKey = LumaSyncedNotebook.buildSyncKey(nb.title)
            seenNbKeys.add(nbKey)
            val linkedDrive = driveByNotebookId[nb.id]
            syncedNotebooks.add(
                LumaSyncedNotebook(
                    syncKey = nbKey,
                    title = nb.title,
                    pageTemplate = nb.pageTemplate,
                    pageWidthPx = nb.pageWidthPx,
                    pageHeightPx = nb.pageHeightPx,
                    driveFileId = linkedDrive?.driveFileId.orEmpty(),
                    isFavorite = favBooksMap["nb::$nbKey"]?.first ?: false,
                    createdAt = nb.createdAt,
                    updatedAt = nb.updatedAt
                )
            )
        }
        for ((delKey, delTs) in deletedNbMap) {
            if (delKey !in seenNbKeys && delTs > 0L) {
                syncedNotebooks.add(
                    LumaSyncedNotebook(
                        syncKey = delKey,
                        title = delKey,
                        updatedAt = 0L,
                        deletedAt = delTs
                    )
                )
            }
        }

        // Favorites
        val favorites = favBooksMap.entries.associate { (k, pair) ->
            k to LumaSyncedFavorite(key = k, isFavorite = pair.first, updatedAt = pair.second)
        }

        // Preferences & favorite fonts
        val readerPrefs = prefsRepo.awaitInitialPreferences()
        val syncMode = vault.getSyncMode()
        val configPayload = DriveRepository.buildConfigPayloadObject(readerPrefs, syncMode)
        val configHash = DriveRepository.computeConfigPayloadHash(readerPrefs, syncMode)
        val lastKnownConfigHash = vault.getLastSyncedConfigHash()
        val storedConfigTs = vault.getConfigUpdatedAtMs()
        val isFactoryDefaultConfig = readerPrefs == com.example.data.model.ReaderPreferences() &&
            syncMode == com.example.drive.DriveSyncMode.WIFI_ONLY
        val configUpdatedAt = when {
            lastKnownConfigHash.isBlank() && storedConfigTs == 0L -> {
                vault.setLastSyncedConfigHash(configHash)
                if (isFactoryDefaultConfig) 0L else now.also { vault.setConfigUpdatedAtMs(it) }
            }
            configHash != lastKnownConfigHash -> {
                val ts = now
                vault.setConfigUpdatedAtMs(ts)
                vault.setLastSyncedConfigHash(configHash)
                ts
            }
            else -> storedConfigTs
        }

        val nbPrefs = runCatching { notebookPrefsStore.prefsFlow.first() }.getOrNull()
        val favFonts = nbPrefs?.favoriteFontIds.orEmpty()
        val favFontsUpdatedAt = vault.getFavoriteFontIdsUpdatedAtMs()
            .takeIf { it > 0L || favFonts.isEmpty() } ?: now

        val combinedDevices = ensureDeviceRegistered(
            devices = cachedDevices,
            currentDevice = currentDevice,
            removedDevices = vault.getRemovedDevices()
        )

        return LumaCloudProfile(
            schemaVersion = 2,
            userId = userId,
            updatedAtMs = now,
            displayName = displayName,
            displayNameUpdatedAtMs = displayNameUpdatedAtMs,
            defaultProvider = defaultProvider,
            defaultProviderUpdatedAtMs = defaultProviderUpdatedAtMs,
            autoSaveEnabled = autoSaveEnabled,
            autoSaveUpdatedAtMs = autoSaveUpdatedAtMs,
            devices = combinedDevices,
            removedDevices = vault.getRemovedDevices(),
            books = syncedBooks,
            bookmarks = syncedBookmarks,
            highlights = syncedHighlights,
            playlists = syncedPlaylists,
            notebooks = syncedNotebooks,
            favorites = favorites,
            favoriteFontIds = favFonts,
            favoriteFontIdsUpdatedAtMs = favFontsUpdatedAt,
            configUpdatedAtMs = configUpdatedAt,
            configJson = configPayload
        )
    }

    private suspend fun applyMergedProfileToLocal(
        merged: LumaCloudProfile,
        ws: LumaDriveWorkspaceState,
        now: Long
    ) {
        vault.replaceRemovedDevices(merged.removedDevices)

        // Favorites map
        val nextFavs = merged.favorites.mapValues { (_, v) -> v.isFavorite to v.updatedAt }
        vault.replaceFavoriteBooksMap(nextFavs)

        // Books: update local documents (progress, metadata), record tombstones, and stage CLOUD_ONLY stubs
        val localDocs = folioDao.getAllDocumentsOnce()
        val docsByKey = localDocs.associateBy { LumaSyncedBook.buildSyncKey(it.title, it.format) }.toMutableMap()
        val driveFiles = driveDao.getAllFilesOnce()
        val driveById = driveFiles.associateBy { it.driveFileId }
        val booksSource = driveRepo.getPreferredBooksSource()
        val notebooksSource = driveRepo.getPreferredNotebooksSource()

        val nextBookUpdatedMap = vault.getBookUpdatedAtMap().toMutableMap()
        val nextDeletedBooks = vault.getDeletedBooks().toMutableMap()

        for (sb in merged.books) {
            val localDoc = docsByKey[sb.syncKey]
            if (sb.deletedAt > sb.updatedAt) {
                nextDeletedBooks[sb.syncKey] = maxOf(nextDeletedBooks[sb.syncKey] ?: 0L, sb.deletedAt)
                if (localDoc != null && sb.deletedAt > maxOf(localDoc.lastOpenedAt, nextBookUpdatedMap[sb.syncKey] ?: 0L)) {
                    folioDao.deleteDocumentById(localDoc.id)
                    docsByKey.remove(sb.syncKey)
                }
                continue
            } else {
                nextDeletedBooks.remove(sb.syncKey)
            }

            if (localDoc != null) {
                val localBookUpdated = maxOf(nextBookUpdatedMap[sb.syncKey] ?: 0L, localDoc.lastOpenedAt)
                val (bestProg, bestUnit, bestTs) = resolveReadingProgress(
                    localProgress = localDoc.progressPercent,
                    localUnit = localDoc.currentUnit,
                    localUpdatedAt = localBookUpdated,
                    remoteProgress = sb.progressPercent,
                    remoteUnit = sb.currentUnit,
                    remoteUpdatedAt = sb.updatedAt
                )
                if (bestProg != localDoc.progressPercent || bestUnit != localDoc.currentUnit || sb.lastOpenedAt > localDoc.lastOpenedAt) {
                    folioDao.updateReadingProgress(
                        id = localDoc.id,
                        unit = bestUnit.coerceIn(0, localDoc.totalUnits.coerceAtLeast(1)),
                        progress = bestProg,
                        timestamp = maxOf(localDoc.lastOpenedAt, sb.lastOpenedAt, bestTs)
                    )
                }
                if (sb.updatedAt > localBookUpdated) {
                    folioDao.updateDocumentMetadata(
                        id = localDoc.id,
                        title = sb.title.ifBlank { localDoc.title },
                        author = sb.author.ifBlank { localDoc.author },
                        genre = sb.genre.ifBlank { localDoc.genre },
                        publisherYear = sb.publisherYear.ifBlank { localDoc.publisherYear },
                        synopsis = sb.synopsis.ifBlank { localDoc.synopsis },
                        badgeTag = sb.badgeTag.ifBlank { localDoc.badgeTag }
                    )
                }
                nextBookUpdatedMap[sb.syncKey] = maxOf(localBookUpdated, sb.updatedAt, bestTs)

                if (sb.driveFileId.isNotBlank() && driveById[sb.driveFileId] == null && booksSource != null) {
                    driveDao.upsertFile(
                        DriveFileEntity(
                            driveFileId = sb.driveFileId,
                            sourceId = booksSource.id,
                            parentFolderId = booksSource.folderId,
                            name = expectedBookRemoteName(sb.title, sb.format),
                            mimeType = mimeForFormat(sb.format),
                            sizeBytes = sb.fileSizeBytes,
                            modifiedTimeMs = sb.updatedAt,
                            localFilePath = localDoc.filePath,
                            localThumbnailPath = localDoc.coverImagePath,
                            linkedDocumentId = localDoc.id,
                            syncStatus = DriveFileSyncStatus.SYNCED.name,
                            localModifiedAt = localDoc.addedAt
                        )
                    )
                }
            } else if (sb.driveFileId.isNotBlank() && driveById[sb.driveFileId] == null && booksSource != null) {
                // Stage lightweight CLOUD_ONLY entry in Drive tab without downloading binary upfront
                driveDao.upsertFile(
                    DriveFileEntity(
                        driveFileId = sb.driveFileId,
                        sourceId = booksSource.id,
                        parentFolderId = booksSource.folderId,
                        name = expectedBookRemoteName(sb.title, sb.format),
                        mimeType = mimeForFormat(sb.format),
                        sizeBytes = sb.fileSizeBytes,
                        modifiedTimeMs = sb.updatedAt,
                        syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name
                    )
                )
                nextBookUpdatedMap[sb.syncKey] = maxOf(nextBookUpdatedMap[sb.syncKey] ?: 0L, sb.updatedAt)
            }
        }
        vault.replaceBookUpdatedAtMap(nextBookUpdatedMap)
        vault.replaceDeletedBooks(nextDeletedBooks)

        // Bookmarks
        val allLocalBookmarks = folioDao.getAllBookmarksOnce()
        val localBookmarksByKey = HashMap<String, BookmarkEntity>()
        val docsById = docsByKey.values.associateBy { it.id }
        for (bm in allLocalBookmarks) {
            val doc = docsById[bm.documentId] ?: continue
            val k = LumaSyncedBookmark.buildKey(LumaSyncedBook.buildSyncKey(doc.title, doc.format), bm.locationKey)
            localBookmarksByKey[k] = bm
        }
        val nextDeletedBm = vault.getDeletedBookmarks().toMutableMap()
        for (bm in merged.bookmarks) {
            val existing = localBookmarksByKey[bm.key]
            if (bm.deletedAt > bm.updatedAt) {
                nextDeletedBm[bm.key] = maxOf(nextDeletedBm[bm.key] ?: 0L, bm.deletedAt)
                if (existing != null && bm.deletedAt > existing.createdAt) {
                    folioDao.deleteBookmark(existing.id)
                }
            } else {
                nextDeletedBm.remove(bm.key)
                val targetDoc = docsByKey[bm.bookKey] ?: continue
                if (existing == null) {
                    folioDao.insertBookmark(
                        BookmarkEntity(
                            documentId = targetDoc.id,
                            locationKey = bm.locationKey,
                            unitIndex = bm.unitIndex,
                            label = bm.label,
                            createdAt = bm.createdAt.takeIf { it > 0L } ?: now
                        )
                    )
                }
            }
        }
        vault.replaceDeletedBookmarks(nextDeletedBm)

        // Highlights & Notes
        val allLocalHl = folioDao.getAllHighlightsOnce()
        val localHlByKey = HashMap<String, HighlightNoteEntity>()
        for (hl in allLocalHl) {
            val doc = docsById[hl.documentId] ?: continue
            val k = LumaSyncedHighlight.buildKey(
                LumaSyncedBook.buildSyncKey(doc.title, doc.format),
                hl.locationKey, hl.chapterIndex, hl.blockIndex, hl.startChar, hl.endChar
            )
            localHlByKey[k] = hl
        }
        val nextHlUpdated = vault.getHighlightUpdatedAtMap().toMutableMap()
        val nextDeletedHl = vault.getDeletedHighlights().toMutableMap()
        for (hl in merged.highlights) {
            val existing = localHlByKey[hl.key]
            if (hl.deletedAt > hl.updatedAt) {
                nextDeletedHl[hl.key] = maxOf(nextDeletedHl[hl.key] ?: 0L, hl.deletedAt)
                val localTs = maxOf(existing?.createdAt ?: 0L, nextHlUpdated[hl.key] ?: 0L)
                if (existing != null && hl.deletedAt > localTs) {
                    folioDao.deleteHighlight(existing.id)
                }
            } else {
                nextDeletedHl.remove(hl.key)
                val targetDoc = docsByKey[hl.bookKey] ?: continue
                if (existing == null) {
                    folioDao.insertHighlight(
                        HighlightNoteEntity(
                            documentId = targetDoc.id,
                            locationKey = hl.locationKey,
                            chapterIndex = hl.chapterIndex,
                            blockIndex = hl.blockIndex,
                            startChar = hl.startChar,
                            endChar = hl.endChar,
                            quotedText = hl.quotedText,
                            colorArgb = hl.colorArgb,
                            noteText = hl.noteText,
                            createdAt = hl.createdAt.takeIf { it > 0L } ?: now
                        )
                    )
                    nextHlUpdated[hl.key] = maxOf(nextHlUpdated[hl.key] ?: 0L, hl.updatedAt)
                } else {
                    val localTs = maxOf(existing.createdAt, nextHlUpdated[hl.key] ?: 0L)
                    if (hl.updatedAt > localTs) {
                        folioDao.updateHighlightNote(existing.id, hl.noteText, hl.colorArgb)
                        nextHlUpdated[hl.key] = hl.updatedAt
                    }
                }
            }
        }
        vault.replaceHighlightUpdatedAtMap(nextHlUpdated)
        vault.replaceDeletedHighlights(nextDeletedHl)

        // Playlists / Collections
        val localPlaylistsByKey = folioDao.getAllPlaylistsOnce()
            .associateBy { LumaSyncedPlaylist.buildKey(it.name) }
            .toMutableMap()
        val localRefs = folioDao.getAllPlaylistRefsOnce()
        val nextPlUpdated = vault.getPlaylistUpdatedAtMap().toMutableMap()
        val nextDeletedPl = vault.getDeletedPlaylists().toMutableMap()
        for (pl in merged.playlists) {
            val existing = localPlaylistsByKey[pl.key]
            if (pl.deletedAt > pl.updatedAt) {
                nextDeletedPl[pl.key] = maxOf(nextDeletedPl[pl.key] ?: 0L, pl.deletedAt)
                val localTs = maxOf(existing?.createdAt ?: 0L, nextPlUpdated[pl.key] ?: 0L)
                if (existing != null && pl.deletedAt > localTs) {
                    folioDao.deletePlaylist(existing.id)
                    localPlaylistsByKey.remove(pl.key)
                }
            } else {
                nextDeletedPl.remove(pl.key)
                val plEntity = if (existing == null) {
                    val newId = folioDao.insertPlaylist(
                        PlaylistEntity(
                            name = pl.name,
                            description = pl.description,
                            accentColorHex = pl.accentColorHex,
                            createdAt = pl.createdAt.takeIf { it > 0L } ?: now
                        )
                    )
                    PlaylistEntity(newId, pl.name, pl.description, pl.accentColorHex, pl.createdAt.takeIf { it > 0L } ?: now).also {
                        localPlaylistsByKey[pl.key] = it
                    }
                } else {
                    existing
                }
                val currentMemberIds = localRefs.filter { it.playlistId == plEntity.id }.map { it.documentId }.toSet()
                for (memberBookKey in pl.memberBookKeys) {
                    val matchedDoc = docsByKey[memberBookKey] ?: continue
                    if (matchedDoc.id !in currentMemberIds) {
                        folioDao.addDocumentToPlaylist(PlaylistDocumentCrossRef(plEntity.id, matchedDoc.id))
                    }
                }
                nextPlUpdated[pl.key] = maxOf(nextPlUpdated[pl.key] ?: 0L, pl.updatedAt)
            }
        }
        vault.replacePlaylistUpdatedAtMap(nextPlUpdated)
        vault.replaceDeletedPlaylists(nextDeletedPl)

        // Notebooks (tombstones + CLOUD_ONLY Drive stubs for remote notebooks)
        val localNotebooksByKey = notebookDao.getAllNotebooksOnce()
            .associateBy { LumaSyncedNotebook.buildSyncKey(it.title) }
        val nextDeletedNb = vault.getDeletedNotebooks().toMutableMap()
        for (nb in merged.notebooks) {
            val localNb = localNotebooksByKey[nb.syncKey]
            if (nb.deletedAt > nb.updatedAt) {
                nextDeletedNb[nb.syncKey] = maxOf(nextDeletedNb[nb.syncKey] ?: 0L, nb.deletedAt)
                if (localNb != null && nb.deletedAt > localNb.updatedAt) {
                    notebookDao.deleteNotebook(localNb.id)
                }
            } else {
                nextDeletedNb.remove(nb.syncKey)
                if (localNb == null && nb.driveFileId.isNotBlank() && driveById[nb.driveFileId] == null && notebooksSource != null) {
                    val remoteName = if (nb.title.lowercase().endsWith(".luma")) nb.title else "${nb.title}.luma"
                    driveDao.upsertFile(
                        DriveFileEntity(
                            driveFileId = nb.driveFileId,
                            sourceId = notebooksSource.id,
                            parentFolderId = notebooksSource.folderId,
                            name = remoteName,
                            mimeType = DriveFileKind.LUMA_MIME,
                            modifiedTimeMs = nb.updatedAt,
                            syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name
                        )
                    )
                }
            }
        }
        vault.replaceDeletedNotebooks(nextDeletedNb)

        // Favorite Fonts
        if (merged.favoriteFontIdsUpdatedAtMs > vault.getFavoriteFontIdsUpdatedAtMs()) {
            notebookPrefsStore.replaceFavoriteFontIds(merged.favoriteFontIds)
            vault.setFavoriteFontIdsUpdatedAtMs(merged.favoriteFontIdsUpdatedAtMs)
        }

        // Settings & Themes (never overwrite aiApiKey)
        val remoteCfg = merged.configJson
        if (remoteCfg != null && merged.configUpdatedAtMs > vault.getConfigUpdatedAtMs()) {
            val curPrefs = prefsRepo.awaitInitialPreferences()
            val curSyncMode = vault.getSyncMode()
            val (appliedPrefs, appliedSyncMode) = DriveRepository.decodeConfigIntoPreferences(
                remoteCfg,
                curPrefs,
                curSyncMode
            )
            prefsRepo.updatePreferences { live ->
                DriveRepository.decodeConfigIntoPreferences(remoteCfg, live, vault.getSyncMode()).first
            }
            if (appliedSyncMode != curSyncMode) {
                vault.saveSyncMode(appliedSyncMode)
            }
            vault.setConfigUpdatedAtMs(merged.configUpdatedAtMs)
            vault.setLastSyncedConfigHash(DriveRepository.computeConfigPayloadHash(appliedPrefs, appliedSyncMode))
        }
    }

    private suspend fun syncUnlinkedLargeFiles(
        profile: LumaCloudProfile,
        ws: LumaDriveWorkspaceState
    ): Pair<LumaCloudProfile, Int> {
        if (!ws.isProvisioned) return profile to 0
        var uploaded = 0

        val docsByKey = folioDao.getAllDocumentsOnce()
            .associateBy { LumaSyncedBook.buildSyncKey(it.title, it.format) }
        val driveFiles = driveDao.getAllFilesOnce()
        val driveByDocId = driveFiles.filter { it.linkedDocumentId > 0L }.associateBy { it.linkedDocumentId }
        val updatedBooks = ArrayList<LumaSyncedBook>(profile.books.size)

        for (book in profile.books) {
            if (book.deletedAt <= book.updatedAt && book.driveFileId.isBlank()) {
                val localDoc = docsByKey[book.syncKey]
                if (localDoc != null && File(localDoc.filePath).exists()) {
                    val res = driveRepo.syncDocumentToDrive(localDoc.id)
                    if (res.isSuccess) {
                        val linked = driveDao.getFileByLinkedDocumentId(localDoc.id)
                        if (linked != null && linked.driveFileId.isNotBlank()) {
                            uploaded++
                            updatedBooks.add(book.copy(driveFileId = linked.driveFileId))
                            continue
                        }
                    }
                }
            } else if (book.driveFileId.isBlank()) {
                val localDoc = docsByKey[book.syncKey]
                val linkedId = localDoc?.let { driveByDocId[it.id]?.driveFileId }.orEmpty()
                if (linkedId.isNotBlank()) {
                    updatedBooks.add(book.copy(driveFileId = linkedId))
                    continue
                }
            }
            updatedBooks.add(book)
        }

        val notebooksByKey = notebookDao.getAllNotebooksOnce()
            .associateBy { LumaSyncedNotebook.buildSyncKey(it.title) }
        val driveByNbId = driveFiles.filter { it.linkedNotebookId > 0L }.associateBy { it.linkedNotebookId }
        val updatedNotebooks = ArrayList<LumaSyncedNotebook>(profile.notebooks.size)

        for (nb in profile.notebooks) {
            if (nb.deletedAt <= nb.updatedAt && nb.driveFileId.isBlank()) {
                val localNb = notebooksByKey[nb.syncKey]
                if (localNb != null) {
                    val res = driveRepo.syncNotebookToDrive(localNb.id)
                    if (res.isSuccess) {
                        val linked = driveDao.getFileByLinkedNotebookId(localNb.id)
                        if (linked != null && linked.driveFileId.isNotBlank()) {
                            uploaded++
                            updatedNotebooks.add(nb.copy(driveFileId = linked.driveFileId))
                            continue
                        }
                    }
                }
            } else if (nb.driveFileId.isBlank()) {
                val localNb = notebooksByKey[nb.syncKey]
                val linkedId = localNb?.let { driveByNbId[it.id]?.driveFileId }.orEmpty()
                if (linkedId.isNotBlank()) {
                    updatedNotebooks.add(nb.copy(driveFileId = linkedId))
                    continue
                }
            }
            updatedNotebooks.add(nb)
        }

        return profile.copy(books = updatedBooks, notebooks = updatedNotebooks) to uploaded
    }

    private fun cacheMergedLookups(profile: LumaCloudProfile) {
        lastSyncedBooksByKey.clear()
        profile.books.forEach { lastSyncedBooksByKey[it.syncKey] = it }

        lastSyncedBookmarksByBook.clear()
        profile.bookmarks.groupBy { it.bookKey }.forEach { (bookKey, list) ->
            lastSyncedBookmarksByBook[bookKey] = list
        }

        lastSyncedHighlightsByBook.clear()
        profile.highlights.groupBy { it.bookKey }.forEach { (bookKey, list) ->
            lastSyncedHighlightsByBook[bookKey] = list
        }

        lastSyncedPlaylists.clear()
        profile.playlists.forEach { lastSyncedPlaylists[it.key] = it }
    }

    private fun ensureDeviceRegistered(
        devices: List<CloudDeviceInfo>,
        currentDevice: CloudDeviceInfo,
        removedDevices: Map<String, Long>
    ): List<CloudDeviceInfo> {
        val others = devices.filter { dev ->
            if (dev.deviceId == currentDevice.deviceId) return@filter false
            val removedAt = removedDevices[dev.deviceId] ?: 0L
            removedAt == 0L || dev.lastActiveAtMs > removedAt
        }.map { it.copy(isCurrentDevice = false) }
            .sortedByDescending { it.lastActiveAtMs }

        // Strictly respect 5-device cap while keeping current device registered
        val keptOthers = others.take(CloudPublicConfig.MAX_SYNC_DEVICES - 1)
        return (listOf(currentDevice.copy(isCurrentDevice = true)) + keptOthers)
            .sortedByDescending { it.lastActiveAtMs }
            .take(CloudPublicConfig.MAX_SYNC_DEVICES)
    }

    private fun expectedBookRemoteName(title: String, format: String): String {
        val ext = format.trim().lowercase()
        val trimmed = title.trim()
        return if (ext.isBlank() || trimmed.lowercase().endsWith(".$ext")) trimmed else "$trimmed.$ext"
    }

    private fun mimeForFormat(format: String): String = when (format.uppercase()) {
        "PDF" -> "application/pdf"
        "EPUB" -> "application/epub+zip"
        "DOCX" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "PPTX" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "TXT" -> "text/plain"
        "FB2" -> "application/x-fictionbook+xml"
        else -> "application/octet-stream"
    }

    companion object {
        private const val TAG = "LumaCloudSync"
        private const val ROLE_PROFILE = "luma_profile"
    }
}
