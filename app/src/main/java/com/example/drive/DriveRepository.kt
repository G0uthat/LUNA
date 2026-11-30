package com.example.drive

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.annotation.VisibleForTesting
import com.example.core.cloud.CloudPublicConfig
import com.example.data.local.DocumentEntity
import com.example.data.local.FolioDatabase
import com.example.data.local.FolioRepository
import com.example.data.local.PlaylistDocumentCrossRef
import com.example.data.local.PlaylistEntity
import com.example.data.local.PreferencesRepository
import com.example.data.model.BookmarkDockSide
import com.example.data.model.DocumentFormat
import com.example.data.model.PageAnimationMode
import com.example.data.model.ReaderFont
import com.example.data.model.ReaderMenuStyle
import com.example.data.model.ReaderPreferences
import com.example.data.model.ReadingTheme
import com.example.data.model.TextAlignOption
import com.example.engine.CoverManager
import com.example.engine.DocumentParser
import com.example.notebook.data.NotebookRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

enum class DriveConflictResolution {
    KEEP_LOCAL,
    KEEP_REMOTE,
    KEEP_BOTH
}

sealed interface DriveOpenTarget {
    data class OpenDocument(val documentId: Long) : DriveOpenTarget
    data class OpenNotebook(val notebookId: Long) : DriveOpenTarget
}

/**
 * Central coordinator for user-owned Google Drive BYOC integration:
 * - Encrypted credentials & OAuth 2.0 PKCE authentication (zero backend)
 * - Multiple Drive folder sources with colors, enable/disable, and default save target
 * - Paginated folder & subfolder reading + lazy thumbnail caching
 * - Confirmation-gated resumable downloads (pause/cancel/resume + low-storage check)
 * - Free local space without deleting from Drive
 * - Resumable uploads for books & `.luma` notebooks + conflict detection & resolution
 * - Offline sync queue with automatic ConnectivityManager network/Wi-Fi retry
 */
class DriveRepository private constructor(
    private val appContext: Context,
    customHttpClient: OkHttpClient? = null
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val db = FolioDatabase.getInstance(appContext)
    private val driveDao = db.driveDao()
    val vault = DriveSecureVault(appContext)
    private val folioRepository = FolioRepository(db.folioDao(), vault)
    private val notebookRepository = NotebookRepository(appContext, db.notebookDao())
    val authManager = if (customHttpClient != null) {
        GoogleDriveAuthManager(appContext, vault, customHttpClient)
    } else {
        GoogleDriveAuthManager(appContext, vault)
    }
    val apiClient = if (customHttpClient != null) {
        GoogleDriveApiClient(vault, authManager, customHttpClient)
    } else {
        GoogleDriveApiClient(vault, authManager)
    }

    val authSnapshot: StateFlow<DriveAuthSnapshot> = vault.authSnapshot
    val sources: Flow<List<DriveSourceEntity>> = driveDao.observeSources()
    val allFiles: Flow<List<DriveFileEntity>> = driveDao.observeAllFiles()
    val syncQueue: Flow<List<DriveSyncTaskEntity>> = driveDao.observeSyncQueue()

    private val _activeTransfer = MutableStateFlow<DriveTransferProgress?>(null)
    val activeTransfer: StateFlow<DriveTransferProgress?> = _activeTransfer.asStateFlow()

    private val _activeConflict = MutableStateFlow<DriveConflictItem?>(null)
    val activeConflict: StateFlow<DriveConflictItem?> = _activeConflict.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _isOnline = MutableStateFlow(checkOnlineNow())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isOnWifi = MutableStateFlow(checkWifiNow())
    val isOnWifi: StateFlow<Boolean> = _isOnWifi.asStateFlow()

    private val nextPageTokens = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val _hasMoreByFolder = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val hasMoreByFolder: StateFlow<Map<String, Boolean>> = _hasMoreByFolder.asStateFlow()

    private val transferPaused = AtomicBoolean(false)
    private val transferCancelled = AtomicBoolean(false)

    private val workspaceMutex = Mutex()
    private val _isProvisioningWorkspace = MutableStateFlow(false)
    private val _workspaceError = MutableStateFlow<String?>(null)
    @Volatile
    private var lastVerifiedWorkspaceSessionMs: Long = 0L

    @Volatile
    var onLocalBookImportedCallback: (suspend (Long) -> Unit)? = null

    @Volatile
    var profileSyncCoordinator: (suspend (String) -> Unit)? = null

    val workspaceState: StateFlow<LumaDriveWorkspaceState> = combine(
        vault.workspaceSnapshot,
        _isProvisioningWorkspace,
        _workspaceError
    ) { snap, busy, err ->
        snap.copy(isProvisioning = busy, lastError = err)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = vault.getWorkspaceSnapshot()
    )

    init {
        registerNetworkMonitor()
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    private fun postStatus(msg: String) {
        _statusMessage.value = msg
    }

    // ─── Auth & Configuration ─────────────────────────────────────────────────

    fun saveClientConfiguration(clientId: String, apiKey: String, useMinimalScope: Boolean) {
        vault.saveClientConfig(clientId, apiKey, useMinimalScope)
        postStatus("Credenciales guardadas localmente de forma cifrada")
    }

    fun saveClientConfigurationQuietly(clientId: String, apiKey: String, useMinimalScope: Boolean) {
        vault.saveClientConfig(clientId, apiKey, useMinimalScope)
    }

    fun setSyncMode(mode: DriveSyncMode) {
        vault.saveSyncMode(mode)
        if (canAutoSyncNow()) {
            scope.launch { processSyncQueue() }
        }
    }

    fun buildSignInIntent(): Result<Intent> = authManager.buildAuthorizationIntent()

    suspend fun handleAuthRedirect(uri: Uri): Result<String> {
        val result = authManager.handleAuthorizationCallback(uri)
        result.onSuccess { email ->
            postStatus("Conectado a Google Drive ($email)")
            val ws = ensureLumaWorkspaceProvisioned(forceRefresh = true).getOrNull()
            if (ws != null) {
                syncSeriesAndConfigMetadata(ws)
            }
            runCatching { profileSyncCoordinator?.invoke("oauth_login") }
            refreshAllEnabledSources()
            processSyncQueue()
        }.onFailure { err ->
            postStatus(err.message ?: "No se pudo iniciar sesión en Google Drive")
        }
        return result
    }

    suspend fun connectManualTokenOrRedirect(input: String): Result<String> {
        val result = authManager.connectWithManualTokenOrRedirect(input)
        result.onSuccess { email ->
            postStatus("Sesión conectada ($email)")
            val ws = ensureLumaWorkspaceProvisioned(forceRefresh = true).getOrNull()
            if (ws != null) {
                syncSeriesAndConfigMetadata(ws)
            }
            refreshAllEnabledSources()
        }.onFailure { err ->
            postStatus(err.message ?: "Token o enlace no válido")
        }
        return result
    }

    suspend fun signOut() {
        authManager.signOut()
        lastVerifiedWorkspaceSessionMs = 0L
        _workspaceError.value = null
        postStatus("Sesión de Google Drive desconectada")
    }

    suspend fun clearLocalWorkspaceStateKeepFiles() = withContext(Dispatchers.IO) {
        val ws = vault.getWorkspaceSnapshot()
        val managedIds = setOf(ws.rootFolderId, ws.librosFolderId, ws.cuadernosFolderId).filter { it.isNotBlank() }
        if (managedIds.isNotEmpty()) {
            for (src in driveDao.getSourcesOnce()) {
                if (src.folderId in managedIds) {
                    driveDao.deleteFilesForSource(src.id)
                    driveDao.deleteSourceById(src.id)
                }
            }
        }
        vault.clearWorkspaceMetadata()
        lastVerifiedWorkspaceSessionMs = 0L
        _workspaceError.value = null
    }

    // ─── Automatic LUMA/ Workspace Provisioning & Metadata Sync ───────────────

    /**
     * Automatically provisions or reuses the unified `LUMA/` structure in the user's Google Drive root:
     * ```
     * LUMA/
     * ├── Libros/
     * ├── Cuadernos/
     * ├── series.json
     * └── config.json
     * ```
     * Never duplicates existing `LUMA` / `Luma` folders and marks any prior user-added sources as read-only
     * without ever deleting them.
     */
    suspend fun ensureLumaWorkspaceProvisioned(forceRefresh: Boolean = false): Result<LumaDriveWorkspaceState> =
        withContext(Dispatchers.IO) {
            workspaceMutex.withLock {
                val auth = vault.authSnapshot.value
                if (!auth.isSignedIn) {
                    return@withContext Result.failure(
                        DriveApiException(401, "Inicia sesión con Google para configurar LUMA en tu Drive.", isAuthError = true)
                    )
                }
                val currentEmail = auth.accountEmail.trim()
                val cached = vault.getWorkspaceSnapshot()
                val sameAccount = cached.ownerEmail.isBlank() ||
                    currentEmail.isBlank() ||
                    cached.ownerEmail.equals(currentEmail, ignoreCase = true)

                if (!_isOnline.value) {
                    return@withContext if (cached.isProvisioned && sameAccount) {
                        ensureManagedWorkspaceSources(cached.librosFolderId, cached.cuadernosFolderId, cached.rootFolderId)
                        Result.success(vault.getWorkspaceSnapshot())
                    } else {
                        Result.failure(
                            DriveApiException(0, "Sin conexión para inicializar LUMA en tu Drive.", isOffline = true)
                        )
                    }
                }

                _isProvisioningWorkspace.value = true
                _workspaceError.value = null
                try {
                    if (!sameAccount && cached.isProvisioned) {
                        clearManagedSourcesForAccountSwitch(cached)
                        vault.clearWorkspaceMetadata()
                        lastVerifiedWorkspaceSessionMs = 0L
                    }

                    val latestCached = vault.getWorkspaceSnapshot()
                    val recentlyVerified = !forceRefresh &&
                        latestCached.isProvisioned &&
                        (System.currentTimeMillis() - lastVerifiedWorkspaceSessionMs) < 120_000L

                    val existingStructureValid = when {
                        recentlyVerified -> true
                        !forceRefresh && latestCached.isProvisioned -> {
                            apiClient.itemExistsAndNotTrashed(latestCached.rootFolderId) &&
                                apiClient.itemExistsAndNotTrashed(latestCached.librosFolderId) &&
                                apiClient.itemExistsAndNotTrashed(latestCached.cuadernosFolderId) &&
                                apiClient.itemExistsAndNotTrashed(latestCached.seriesFileId) &&
                                apiClient.itemExistsAndNotTrashed(latestCached.configFileId)
                        }
                        else -> false
                    }

                    val finalState = if (existingStructureValid) {
                        lastVerifiedWorkspaceSessionMs = System.currentTimeMillis()
                        ensureManagedWorkspaceSources(
                            librosFolderId = latestCached.librosFolderId,
                            cuadernosFolderId = latestCached.cuadernosFolderId,
                            rootFolderId = latestCached.rootFolderId
                        )
                        vault.getWorkspaceSnapshot()
                    } else {
                        val rootFolder = apiClient.ensureFolder(
                            name = CloudPublicConfig.LUMA_ROOT_FOLDER_NAME,
                            parentId = "root",
                            lumaRole = ROLE_ROOT
                        )
                        val librosFolder = apiClient.ensureFolder(
                            name = CloudPublicConfig.LUMA_BOOKS_SUBFOLDER,
                            parentId = rootFolder.folderId,
                            lumaRole = ROLE_LIBROS
                        )
                        val cuadernosFolder = apiClient.ensureFolder(
                            name = CloudPublicConfig.LUMA_NOTEBOOKS_SUBFOLDER,
                            parentId = rootFolder.folderId,
                            lumaRole = ROLE_CUADERNOS
                        )

                        val existingSeries = apiClient.findItemInParent(
                            parentId = rootFolder.folderId,
                            name = CloudPublicConfig.LUMA_SERIES_FILE_NAME,
                            mimeType = "application/json",
                            lumaRole = ROLE_SERIES
                        )
                        val seriesFile = if (existingSeries != null) {
                            runCatching {
                                apiClient.patchAppProperties(
                                    existingSeries.id,
                                    mapOf("lumaApp" to "luma", "lumaRole" to ROLE_SERIES)
                                )
                            }
                            existingSeries
                        } else {
                            apiClient.upsertJsonFile(
                                name = CloudPublicConfig.LUMA_SERIES_FILE_NAME,
                                parentId = rootFolder.folderId,
                                lumaRole = ROLE_SERIES,
                                jsonContent = encodeCurrentSeriesJson()
                            )
                        }

                        val existingConfig = apiClient.findItemInParent(
                            parentId = rootFolder.folderId,
                            name = CloudPublicConfig.LUMA_CONFIG_FILE_NAME,
                            mimeType = "application/json",
                            lumaRole = ROLE_CONFIG
                        )
                        val configFile = if (existingConfig != null) {
                            runCatching {
                                apiClient.patchAppProperties(
                                    existingConfig.id,
                                    mapOf("lumaApp" to "luma", "lumaRole" to ROLE_CONFIG)
                                )
                            }
                            existingConfig
                        } else {
                            val prefs = PreferencesRepository.getInstance(appContext).awaitInitialPreferences()
                            val syncMode = vault.getSyncMode()
                            val isFactoryDefaults = prefs == com.example.data.model.ReaderPreferences() &&
                                syncMode == DriveSyncMode.WIFI_ONLY
                            val initTs = if (isFactoryDefaults) 0L else System.currentTimeMillis()
                            val json = encodeConfigJson(prefs, syncMode, updatedAtMs = initTs)
                            val created = apiClient.upsertJsonFile(
                                name = CloudPublicConfig.LUMA_CONFIG_FILE_NAME,
                                parentId = rootFolder.folderId,
                                lumaRole = ROLE_CONFIG,
                                jsonContent = json
                            )
                            if (initTs > 0L) {
                                vault.setConfigUpdatedAtMs(initTs)
                            }
                            vault.setLastSyncedConfigHash(computeConfigPayloadHash(prefs, syncMode))
                            created
                        }

                        vault.saveWorkspaceIds(
                            rootFolderId = rootFolder.folderId,
                            librosFolderId = librosFolder.folderId,
                            cuadernosFolderId = cuadernosFolder.folderId,
                            seriesFileId = seriesFile.id,
                            configFileId = configFile.id,
                            ownerEmail = currentEmail
                        )
                        ensureManagedWorkspaceSources(
                            librosFolderId = librosFolder.folderId,
                            cuadernosFolderId = cuadernosFolder.folderId,
                            rootFolderId = rootFolder.folderId
                        )
                        lastVerifiedWorkspaceSessionMs = System.currentTimeMillis()
                        vault.getWorkspaceSnapshot()
                    }
                    Result.success(finalState)
                } catch (e: DriveApiException) {
                    _workspaceError.value = e.userMessage
                    postStatus(e.userMessage)
                    Result.failure(e)
                } catch (t: Throwable) {
                    val msg = t.localizedMessage ?: "No se pudo configurar LUMA en tu Google Drive."
                    _workspaceError.value = msg
                    postStatus(msg)
                    Result.failure(t)
                } finally {
                    _isProvisioningWorkspace.value = false
                }
            }
        }

    private suspend fun clearManagedSourcesForAccountSwitch(oldWs: LumaDriveWorkspaceState) {
        val oldIds = setOf(oldWs.rootFolderId, oldWs.librosFolderId, oldWs.cuadernosFolderId).filter { it.isNotBlank() }
        if (oldIds.isEmpty()) return
        for (src in driveDao.getSourcesOnce()) {
            if (src.folderId in oldIds) {
                driveDao.deleteFilesForSource(src.id)
                driveDao.deleteSourceById(src.id)
            }
        }
    }

    private suspend fun ensureManagedWorkspaceSources(
        librosFolderId: String,
        cuadernosFolderId: String,
        rootFolderId: String
    ) {
        val currentSources = driveDao.getSourcesOnce()
        val managedIds = setOf(librosFolderId, cuadernosFolderId, rootFolderId).filter { it.isNotBlank() }

        // Preserve any prior user-added sources as read-only (never delete them automatically)
        val legacyReadOnlyIds = currentSources
            .map { it.folderId }
            .filter { it.isNotBlank() && it !in managedIds }
            .toSet()
        vault.setFoldersReadOnly(legacyReadOnlyIds)

        driveDao.clearDefaultSourceFlags()

        val existingLibros = currentSources.firstOrNull { it.folderId == librosFolderId }
        val librosSource = DriveSourceEntity(
            id = existingLibros?.id ?: 0L,
            name = WORKSPACE_BOOKS_SOURCE_NAME,
            folderId = librosFolderId,
            folderLink = "https://drive.google.com/drive/folders/$librosFolderId",
            accentColorHex = 0xFF2563EBL,
            enabled = true,
            isDefaultSaveTarget = true,
            lastSyncedAt = existingLibros?.lastSyncedAt ?: 0L,
            createdAt = existingLibros?.createdAt ?: System.currentTimeMillis()
        )
        driveDao.upsertSource(librosSource)

        val existingCuadernos = currentSources.firstOrNull { it.folderId == cuadernosFolderId }
        val cuadernosSource = DriveSourceEntity(
            id = existingCuadernos?.id ?: 0L,
            name = WORKSPACE_NOTEBOOKS_SOURCE_NAME,
            folderId = cuadernosFolderId,
            folderLink = "https://drive.google.com/drive/folders/$cuadernosFolderId",
            accentColorHex = 0xFF7C3AEDL,
            enabled = true,
            isDefaultSaveTarget = false,
            lastSyncedAt = existingCuadernos?.lastSyncedAt ?: 0L,
            createdAt = existingCuadernos?.createdAt ?: System.currentTimeMillis()
        )
        driveDao.upsertSource(cuadernosSource)
    }

    /**
     * Synchronizes `LUMA/series.json` and `LUMA/config.json` across devices without leaking secrets
     * and without dropping existing local series or books.
     */
    suspend fun syncSeriesAndConfigMetadata(ws: LumaDriveWorkspaceState) = withContext(Dispatchers.IO) {
        if (!_isOnline.value || !ws.isProvisioned) return@withContext
        runCatching { syncSeriesJsonInternal(ws) }
        runCatching { syncConfigJsonInternal(ws) }
    }

    private suspend fun syncSeriesJsonInternal(ws: LumaDriveWorkspaceState) {
        val raw = runCatching { apiClient.readSmallTextFile(ws.seriesFileId) }.getOrNull().orEmpty()
        val remotePlaylists = decodeSeriesJson(raw)
        val folioDao = db.folioDao()

        val localDocs = folioDao.observeLibraryDocuments().first()
        var localPlaylists = folioDao.observeAllPlaylists().first()
        var localRefs = folioDao.observeAllPlaylistRefs().first()

        // 1. Merge remote playlists -> local Room DB
        val playlistByNameLower = localPlaylists.associateBy { it.name.trim().lowercase() }.toMutableMap()
        val docByTitleFormat = localDocs.associateBy {
            normalizeBookKey(it.title, it.format)
        }
        val docByTitleOnly = localDocs.groupBy { it.title.trim().lowercase() }

        for (rp in remotePlaylists) {
            val key = rp.name.trim().lowercase()
            if (key.isBlank()) continue
            var targetPl = playlistByNameLower[key]
            if (targetPl == null) {
                val insertedId = folioDao.insertPlaylist(
                    PlaylistEntity(
                        name = rp.name.trim(),
                        description = rp.description,
                        accentColorHex = rp.accentColorHex,
                        createdAt = rp.createdAt
                    )
                )
                targetPl = PlaylistEntity(
                    id = insertedId,
                    name = rp.name.trim(),
                    description = rp.description,
                    accentColorHex = rp.accentColorHex,
                    createdAt = rp.createdAt
                )
                playlistByNameLower[key] = targetPl
            }

            val existingMemberIds = localRefs
                .filter { it.playlistId == targetPl.id }
                .map { it.documentId }
                .toSet()

            for (member in rp.members) {
                val matchedDoc = docByTitleFormat[normalizeBookKey(member.title, member.format)]
                    ?: docByTitleOnly[member.title.trim().lowercase()]?.firstOrNull()
                if (matchedDoc != null && matchedDoc.id !in existingMemberIds) {
                    folioDao.addDocumentToPlaylist(
                        PlaylistDocumentCrossRef(
                            playlistId = targetPl.id,
                            documentId = matchedDoc.id
                        )
                    )
                }
            }
        }

        // 2. Re-read merged local playlists & upload if local has playlists or members absent remotely
        localPlaylists = folioDao.observeAllPlaylists().first()
        localRefs = folioDao.observeAllPlaylistRefs().first()
        val mergedJson = encodeSeriesSnapshot(localPlaylists, localRefs, localDocs, remotePlaylists)
        val remoteNormalized = encodeSeriesSnapshotFromModels(remotePlaylists)
        if (mergedJson.optJSONArray("playlists")?.toString() != remoteNormalized.optJSONArray("playlists")?.toString()) {
            apiClient.upsertJsonFile(
                name = CloudPublicConfig.LUMA_SERIES_FILE_NAME,
                parentId = ws.rootFolderId,
                lumaRole = ROLE_SERIES,
                jsonContent = mergedJson.toString(2),
                existingFileId = ws.seriesFileId
            )
        }
    }

    private suspend fun syncConfigJsonInternal(ws: LumaDriveWorkspaceState) {
        val prefsRepo = PreferencesRepository.getInstance(appContext)
        val localPrefs = prefsRepo.awaitInitialPreferences()
        val localSyncMode = vault.getSyncMode()
        val localHash = computeConfigPayloadHash(localPrefs, localSyncMode)

        val rawRemote = runCatching { apiClient.readSmallTextFile(ws.configFileId) }.getOrNull().orEmpty()
        val remoteParsed = runCatching { if (rawRemote.isBlank()) null else JSONObject(rawRemote) }.getOrNull()
        val remoteUpdatedAt = remoteParsed?.optLong("updatedAtMs", 0L) ?: 0L
        val lastSyncedTs = vault.getConfigUpdatedAtMs()
        val lastSyncedHash = vault.getLastSyncedConfigHash()

        if (remoteParsed != null) {
            val (appliedPrefs, appliedSyncMode) = decodeConfigIntoPreferences(remoteParsed, localPrefs, localSyncMode)
            val remoteHash = computeConfigPayloadHash(appliedPrefs, appliedSyncMode)
            if (remoteHash == localHash) {
                if (remoteUpdatedAt > 0L) vault.setConfigUpdatedAtMs(remoteUpdatedAt)
                vault.setLastSyncedConfigHash(localHash)
                return
            }
            val localUnchangedSinceLastSync = lastSyncedHash.isBlank() || localHash == lastSyncedHash
            val shouldPullRemote = lastSyncedTs == 0L || (remoteUpdatedAt > lastSyncedTs && localUnchangedSinceLastSync)
            if (shouldPullRemote) {
                prefsRepo.updatePreferences { cur ->
                    decodeConfigIntoPreferences(remoteParsed, cur, vault.getSyncMode()).first
                }
                if (appliedSyncMode != localSyncMode) {
                    vault.saveSyncMode(appliedSyncMode)
                }
                val resolvedTs = remoteUpdatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                vault.setConfigUpdatedAtMs(resolvedTs)
                vault.setLastSyncedConfigHash(remoteHash)
                return
            }
        }

        // Push local config to LUMA/config.json
        val now = System.currentTimeMillis()
        val json = encodeConfigJson(localPrefs, localSyncMode, updatedAtMs = now)
        apiClient.upsertJsonFile(
            name = CloudPublicConfig.LUMA_CONFIG_FILE_NAME,
            parentId = ws.rootFolderId,
            lumaRole = ROLE_CONFIG,
            jsonContent = json,
            existingFileId = ws.configFileId
        )
        vault.setConfigUpdatedAtMs(now)
        vault.setLastSyncedConfigHash(localHash)
    }

    private suspend fun encodeCurrentSeriesJson(): String {
        val folioDao = db.folioDao()
        val docs = folioDao.observeLibraryDocuments().first()
        val playlists = folioDao.observeAllPlaylists().first()
        val refs = folioDao.observeAllPlaylistRefs().first()
        return encodeSeriesSnapshot(playlists, refs, docs, emptyList()).toString(2)
    }

    /**
     * Migrates files from a read-only legacy folder source into `LUMA/Libros` or `LUMA/Cuadernos`.
     * Set [moveFiles] to true to move (zero duplicates), or false to copy while leaving originals intact.
     * Set [unlinkSourceAfter] to true to remove the legacy folder from Luma's local list (never deletes Drive files).
     */
    suspend fun migrateLegacySourceToLumaWorkspace(
        legacySource: DriveSourceEntity,
        moveFiles: Boolean,
        unlinkSourceAfter: Boolean = false
    ): Result<Int> = withContext(Dispatchers.IO) {
        val ws = ensureLumaWorkspaceProvisioned().getOrElse { return@withContext Result.failure(it) }
        val booksSource = driveDao.getSourceByFolderId(ws.librosFolderId)
            ?: return@withContext Result.failure(DriveApiException(500, "No se encontró LUMA/Libros."))
        val notebooksSource = driveDao.getSourceByFolderId(ws.cuadernosFolderId)
            ?: return@withContext Result.failure(DriveApiException(500, "No se encontró LUMA/Cuadernos."))

        if (!_isOnline.value) {
            return@withContext Result.failure(DriveApiException(0, "Se requiere internet para migrar archivos a LUMA.", isOffline = true))
        }

        var files = driveDao.getFolderFilesOnce(legacySource.id, legacySource.folderId).filter { !it.isFolder }
        if (files.isEmpty()) {
            refreshFolder(legacySource.id, legacySource.folderId, loadMore = false)
            files = driveDao.getFolderFilesOnce(legacySource.id, legacySource.folderId).filter { !it.isFolder }
        }

        var migratedCount = 0
        try {
            for (file in files) {
                val targetSource = if (file.kind == DriveFileKind.LUMA_NOTEBOOK) notebooksSource else booksSource
                if (moveFiles) {
                    val moved = apiClient.moveFile(file.driveFileId, targetSource.folderId, file.parentFolderId)
                    driveDao.upsertFile(
                        file.copy(
                            sourceId = targetSource.id,
                            parentFolderId = targetSource.folderId,
                            name = moved.name,
                            modifiedTimeMs = moved.modifiedTimeMs.takeIf { it > 0L } ?: file.modifiedTimeMs
                        )
                    )
                } else {
                    val copied = apiClient.copyFileToFolder(file.driveFileId, targetSource.folderId)
                    driveDao.upsertFile(
                        DriveFileEntity(
                            driveFileId = copied.id,
                            sourceId = targetSource.id,
                            parentFolderId = targetSource.folderId,
                            name = copied.name,
                            mimeType = copied.mimeType,
                            sizeBytes = copied.sizeBytes.takeIf { it > 0L } ?: file.sizeBytes,
                            modifiedTimeMs = copied.modifiedTimeMs,
                            md5Checksum = copied.md5Checksum,
                            thumbnailLink = copied.thumbnailLink,
                            syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name
                        )
                    )
                }
                migratedCount++
            }
            refreshFolder(booksSource.id, booksSource.folderId, loadMore = false)
            refreshFolder(notebooksSource.id, notebooksSource.folderId, loadMore = false)
            if (unlinkSourceAfter) {
                deleteSource(legacySource.id)
                vault.removeReadOnlyFolderId(legacySource.folderId)
            } else {
                refreshFolder(legacySource.id, legacySource.folderId, loadMore = false)
            }
            val verb = if (moveFiles) "movidos" else "copiados"
            postStatus("$migratedCount archivo(s) $verb a LUMA/")
            Result.success(migratedCount)
        } catch (e: DriveApiException) {
            postStatus(e.userMessage)
            Result.failure(e)
        } catch (t: Throwable) {
            val msg = t.localizedMessage ?: "No se pudieron migrar los archivos a LUMA."
            postStatus(msg)
            Result.failure(t)
        }
    }

    // ─── Multiple Sources CRUD ────────────────────────────────────────────────

    suspend fun addSourceFromLink(
        rawLinkOrId: String,
        customName: String,
        accentColorHex: Long,
        makeDefault: Boolean
    ): Result<DriveSourceEntity> = withContext(Dispatchers.IO) {
        val folderId = DriveFolderLinkParser.extractFolderId(rawLinkOrId)
            ?: return@withContext Result.failure(
                DriveApiException(
                    400,
                    "Enlace inválido. Pega un enlace de carpeta de Google Drive (drive.google.com/drive/folders/…)."
                )
            )

        val existing = driveDao.getSourceByFolderId(folderId)
        if (existing != null) {
            return@withContext Result.failure(
                DriveApiException(409, "Esta carpeta ya está agregada como '${existing.name}'.")
            )
        }

        val validation = runCatching { apiClient.validateFolder(folderId) }
        val remoteInfo = validation.getOrElse { err ->
            val msg = (err as? DriveApiException)?.userMessage ?: err.localizedMessage ?: "No se pudo validar la carpeta."
            postStatus(msg)
            return@withContext Result.failure(err)
        }

        val currentSources = driveDao.getSourcesOnce()
        val shouldBeDefault = makeDefault || currentSources.isEmpty()
        if (shouldBeDefault) {
            driveDao.clearDefaultSourceFlags()
        }

        val entity = DriveSourceEntity(
            name = customName.trim().ifBlank { remoteInfo.name },
            folderId = folderId,
            folderLink = rawLinkOrId.trim(),
            accentColorHex = accentColorHex,
            enabled = true,
            isDefaultSaveTarget = shouldBeDefault,
            lastSyncedAt = 0L
        )
        val newId = driveDao.upsertSource(entity)
        val saved = entity.copy(id = newId)
        postStatus("Fuente '${saved.name}' validada y conectada")
        refreshFolder(saved.id, saved.folderId, loadMore = false)
        Result.success(saved)
    }

    suspend fun setSourceEnabled(sourceId: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        driveDao.setSourceEnabled(sourceId, enabled)
    }

    suspend fun setDefaultSource(sourceId: Long) = withContext(Dispatchers.IO) {
        driveDao.clearDefaultSourceFlags()
        driveDao.setDefaultSourceFlag(sourceId)
        postStatus("Carpeta de guardado por defecto actualizada")
    }

    suspend fun updateSourceAppearance(sourceId: Long, name: String, colorHex: Long) = withContext(Dispatchers.IO) {
        val clean = name.trim()
        if (clean.isNotEmpty()) {
            driveDao.updateSourceAppearance(sourceId, clean, colorHex)
        }
    }

    suspend fun deleteSource(sourceId: Long) = withContext(Dispatchers.IO) {
        val existing = driveDao.getSourceById(sourceId)
        driveDao.deleteFilesForSource(sourceId)
        driveDao.deleteSourceById(sourceId)
        if (existing != null) {
            vault.removeReadOnlyFolderId(existing.folderId)
        }
        val remaining = driveDao.getSourcesOnce()
        val ws = vault.getWorkspaceSnapshot()
        if (remaining.isNotEmpty() && remaining.none { it.isDefaultSaveTarget }) {
            val writable = remaining.firstOrNull { !ws.isReadOnlySource(it.folderId) }
            if (writable != null) {
                driveDao.setDefaultSourceFlag(writable.id)
            }
        }
        postStatus("Fuente desconectada (tus archivos en Drive siguen intactos)")
    }

    suspend fun getDefaultSource(): DriveSourceEntity? = getPreferredBooksSource()

    suspend fun getPreferredBooksSource(): DriveSourceEntity? = withContext(Dispatchers.IO) {
        val ws = vault.getWorkspaceSnapshot()
        val all = driveDao.getSourcesOnce()
        if (ws.librosFolderId.isNotBlank()) {
            all.firstOrNull { it.folderId == ws.librosFolderId && it.enabled }?.let { return@withContext it }
        }
        all.firstOrNull { it.isDefaultSaveTarget && it.enabled && !ws.isReadOnlySource(it.folderId) }
            ?: all.firstOrNull { it.enabled && !ws.isReadOnlySource(it.folderId) }
    }

    suspend fun getPreferredNotebooksSource(): DriveSourceEntity? = withContext(Dispatchers.IO) {
        val ws = vault.getWorkspaceSnapshot()
        val all = driveDao.getSourcesOnce()
        if (ws.cuadernosFolderId.isNotBlank()) {
            all.firstOrNull { it.folderId == ws.cuadernosFolderId && it.enabled }?.let { return@withContext it }
        }
        all.firstOrNull { it.enabled && !ws.isReadOnlySource(it.folderId) }
    }

    // ─── Folder Browsing, Pagination & Lazy Thumbnails ────────────────────────

    suspend fun refreshAllEnabledSources() = withContext(Dispatchers.IO) {
        val enabled = driveDao.getSourcesOnce().filter { it.enabled }
        if (enabled.isEmpty()) return@withContext
        _isRefreshing.value = true
        try {
            var lastErr: String? = null
            for (src in enabled) {
                refreshFolder(src.id, src.folderId, loadMore = false).onFailure { err ->
                    lastErr = (err as? DriveApiException)?.userMessage ?: err.localizedMessage
                }
            }
            if (lastErr != null) {
                postStatus(lastErr!!)
            } else {
                postStatus("Fuentes de Drive actualizadas")
            }
        } finally {
            _isRefreshing.value = false
        }
    }

    suspend fun refreshFolder(
        sourceId: Long,
        folderId: String,
        loadMore: Boolean = false
    ): Result<Int> = withContext(Dispatchers.IO) {
        val pageKey = "$sourceId:$folderId"
        val tokenToUse = if (loadMore) nextPageTokens[pageKey] else null
        if (loadMore && tokenToUse.isNullOrBlank()) return@withContext Result.success(0)

        _isRefreshing.value = true
        try {
            val page = apiClient.listFolderPage(folderId = folderId, pageToken = tokenToUse, pageSize = 50)
            if (page.nextPageToken != null) {
                nextPageTokens[pageKey] = page.nextPageToken
            } else {
                nextPageTokens.remove(pageKey)
            }
            _hasMoreByFolder.value = _hasMoreByFolder.value.toMutableMap().apply {
                put(pageKey, page.nextPageToken != null)
            }

            val existingMap = driveDao.getFolderFilesOnce(sourceId, folderId).associateBy { it.driveFileId }
            val mapped = page.files.map { remote ->
                val prev = existingMap[remote.id]
                val hasLocal = prev != null && prev.localFilePath.isNotBlank() && File(prev.localFilePath).exists()
                val nextStatus = when {
                    prev == null -> DriveFileSyncStatus.CLOUD_ONLY.name
                    prev.status == DriveFileSyncStatus.PENDING_UPLOAD && remote.modifiedTimeMs > prev.modifiedTimeMs -> {
                        // Both local & remote changed -> flag conflict!
                        _activeConflict.value = DriveConflictItem(
                            driveFileId = remote.id,
                            fileName = remote.name,
                            sourceId = sourceId,
                            parentFolderId = folderId,
                            localModifiedMs = prev.localModifiedAt,
                            remoteModifiedMs = remote.modifiedTimeMs,
                            localFilePath = prev.localFilePath,
                            linkedDocumentId = prev.linkedDocumentId,
                            linkedNotebookId = prev.linkedNotebookId
                        )
                        DriveFileSyncStatus.CONFLICT.name
                    }
                    prev.status == DriveFileSyncStatus.PENDING_UPLOAD -> DriveFileSyncStatus.PENDING_UPLOAD.name
                    hasLocal -> DriveFileSyncStatus.SYNCED.name
                    else -> DriveFileSyncStatus.CLOUD_ONLY.name
                }

                DriveFileEntity(
                    driveFileId = remote.id,
                    sourceId = sourceId,
                    parentFolderId = folderId,
                    name = remote.name,
                    mimeType = remote.mimeType,
                    sizeBytes = remote.sizeBytes,
                    modifiedTimeMs = remote.modifiedTimeMs,
                    md5Checksum = remote.md5Checksum,
                    thumbnailLink = remote.thumbnailLink,
                    localFilePath = if (hasLocal) prev!!.localFilePath else "",
                    localThumbnailPath = prev?.localThumbnailPath.orEmpty(),
                    linkedDocumentId = prev?.linkedDocumentId ?: 0L,
                    linkedNotebookId = prev?.linkedNotebookId ?: 0L,
                    syncStatus = nextStatus,
                    localModifiedAt = prev?.localModifiedAt ?: 0L,
                    lastError = ""
                )
            }
            driveDao.upsertFiles(mapped)

            if (!loadMore && page.nextPageToken == null) {
                val keepIds = mapped.map { it.driveFileId }
                if (keepIds.isNotEmpty()) {
                    driveDao.pruneMissingFolderFiles(sourceId, folderId, keepIds)
                } else {
                    driveDao.clearFolderFiles(sourceId, folderId)
                }
            }
            driveDao.updateSourceLastSynced(sourceId, System.currentTimeMillis())
            Result.success(mapped.size)
        } catch (e: DriveApiException) {
            postStatus(e.userMessage)
            Result.failure(e)
        } catch (t: Throwable) {
            postStatus(t.localizedMessage ?: "No se pudo leer la carpeta de Drive")
            Result.failure(t)
        } finally {
            _isRefreshing.value = false
        }
    }

    /**
     * Lazy-loads a single Drive file thumbnail on demand (never blocks UI scroll).
     */
    suspend fun ensureThumbnailLoaded(file: DriveFileEntity): String? = withContext(Dispatchers.IO) {
        if (file.localThumbnailPath.isNotBlank() && File(file.localThumbnailPath).exists()) {
            return@withContext file.localThumbnailPath
        }
        val thumbDir = File(appContext.cacheDir, "drive_thumbs").apply { mkdirs() }
        val destThumb = File(thumbDir, "thumb_${DriveFolderLinkParser.sanitizeLocalFileName(file.driveFileId)}.jpg")

        // If already downloaded locally, generate real first-page PDF/image/.luma thumbnail locally!
        if (file.isDownloadedLocally) {
            val localFile = File(file.localFilePath)
            val generated = when (file.kind) {
                DriveFileKind.PDF -> CoverManager.generateOrExtractCover(
                    context = appContext,
                    sourceFile = localFile,
                    format = DocumentFormat.PDF,
                    title = file.name.substringBeforeLast('.'),
                    author = "Google Drive",
                    accentColorHex = 0xFF2563EBL
                )
                DriveFileKind.LUMA_NOTEBOOK -> LumaNotebookPackager.extractThumbnailFromPackage(localFile, destThumb)
                DriveFileKind.IMAGE -> localFile.absolutePath
                else -> null
            }
            if (!generated.isNullOrBlank()) {
                driveDao.updateLocalThumbnail(file.driveFileId, generated)
                return@withContext generated
            }
        }

        if (file.thumbnailLink.isNotBlank()) {
            if (apiClient.downloadThumbnail(file.thumbnailLink, destThumb)) {
                driveDao.updateLocalThumbnail(file.driveFileId, destThumb.absolutePath)
                return@withContext destThumb.absolutePath
            }
        }
        null
    }

    // ─── Tap-to-Open, Resumable Download, Pause/Cancel & Free Space ───────────

    fun pauseActiveTransfer() {
        transferPaused.set(true)
        _activeTransfer.value = _activeTransfer.value?.copy(isPaused = true, speedBytesPerSec = 0L)
    }

    fun resumeActiveTransfer() {
        transferPaused.set(false)
        _activeTransfer.value = _activeTransfer.value?.copy(isPaused = false)
    }

    fun cancelActiveTransfer() {
        transferCancelled.set(true)
        transferPaused.set(false)
    }

    /**
     * Opens an already-downloaded Drive item immediately, or downloads it with resumable progress
     * and imports it into Luma's Reader or Study Notebook Studio.
     */
    suspend fun downloadAndOpenFile(file: DriveFileEntity): Result<DriveOpenTarget> = withContext(Dispatchers.IO) {
        // Already downloaded & linked -> open directly without asking!
        if (file.isDownloadedLocally) {
            resolveExistingOpenTarget(file)?.let { return@withContext Result.success(it) }
        }

        val cacheDir = File(appContext.filesDir, "drive_cache").apply { mkdirs() }
        val extSuffix = resolveExpectedExtension(file)
        val safeBase = DriveFolderLinkParser.sanitizeLocalFileName(file.name)
        val finalName = if (extSuffix.isNotEmpty() && !safeBase.lowercase().endsWith(extSuffix)) {
            "${safeBase}$extSuffix"
        } else safeBase
        val destFile = File(cacheDir, "${file.driveFileId}_$finalName")
        val canonicalRoot = cacheDir.canonicalPath + File.separator
        if (!destFile.canonicalPath.startsWith(canonicalRoot)) {
            return@withContext Result.failure(DriveApiException(400, "Nombre de archivo inválido."))
        }

        transferPaused.set(false)
        transferCancelled.set(false)
        driveDao.updateFileSyncStatus(file.driveFileId, DriveFileSyncStatus.DOWNLOADING.name)
        _activeTransfer.value = DriveTransferProgress(
            transferId = file.driveFileId,
            fileName = file.name,
            isUpload = false,
            bytesTransferred = 0L,
            totalBytes = file.sizeBytes,
            speedBytesPerSec = 0L
        )

        return@withContext try {
            val downloadedFile = apiClient.downloadFileResumable(
                driveFileId = file.driveFileId,
                mimeType = file.mimeType,
                destFile = destFile,
                expectedSizeBytes = file.sizeBytes,
                isPaused = { transferPaused.get() },
                isCancelled = { transferCancelled.get() },
                onProgress = { bytes, total, speed ->
                    _activeTransfer.value = DriveTransferProgress(
                        transferId = file.driveFileId,
                        fileName = file.name,
                        isUpload = false,
                        bytesTransferred = bytes,
                        totalBytes = total,
                        speedBytesPerSec = speed,
                        isPaused = transferPaused.get()
                    )
                }
            )
            _activeTransfer.value = null
            val openTarget = importLocalDriveFileToLuma(file, downloadedFile)
            Result.success(openTarget)
        } catch (e: GoogleDriveApiClient.DownloadCancelledException) {
            _activeTransfer.value = null
            driveDao.updateFileSyncStatus(file.driveFileId, DriveFileSyncStatus.CLOUD_ONLY.name)
            postStatus("Descarga cancelada")
            Result.failure(e)
        } catch (e: DriveApiException) {
            _activeTransfer.value = null
            driveDao.updateFileSyncStatus(file.driveFileId, DriveFileSyncStatus.ERROR.name, e.userMessage)
            postStatus(e.userMessage)
            Result.failure(e)
        } catch (t: Throwable) {
            _activeTransfer.value = null
            val msg = t.localizedMessage ?: "Error descargando archivo de Google Drive."
            driveDao.updateFileSyncStatus(file.driveFileId, DriveFileSyncStatus.ERROR.name, msg)
            postStatus(msg)
            Result.failure(t)
        }
    }

    private suspend fun resolveExistingOpenTarget(file: DriveFileEntity): DriveOpenTarget? {
        if (file.linkedNotebookId > 0L && notebookRepository.getNotebook(file.linkedNotebookId) != null) {
            return DriveOpenTarget.OpenNotebook(file.linkedNotebookId)
        }
        if (file.linkedDocumentId > 0L && folioRepository.getDocumentById(file.linkedDocumentId) != null) {
            return DriveOpenTarget.OpenDocument(file.linkedDocumentId)
        }
        val localFile = File(file.localFilePath)
        if (localFile.exists()) {
            return importLocalDriveFileToLuma(file, localFile)
        }
        return null
    }

    private suspend fun importLocalDriveFileToLuma(
        file: DriveFileEntity,
        localFile: File
    ): DriveOpenTarget {
        val kind = file.kind
        when (kind) {
            DriveFileKind.LUMA_NOTEBOOK -> {
                val nbId = LumaNotebookPackager.importNotebookPackage(
                    context = appContext,
                    notebookDao = db.notebookDao(),
                    lumaFile = localFile,
                    overwriteNotebookId = file.linkedNotebookId.takeIf { it > 0L }
                )
                val nb = notebookRepository.getNotebook(nbId)
                driveDao.upsertFile(
                    file.copy(
                        localFilePath = localFile.absolutePath,
                        localThumbnailPath = nb?.coverImagePath?.takeIf { it.isNotBlank() } ?: file.localThumbnailPath,
                        linkedNotebookId = nbId,
                        syncStatus = DriveFileSyncStatus.SYNCED.name,
                        localModifiedAt = System.currentTimeMillis(),
                        lastError = ""
                    )
                )
                return DriveOpenTarget.OpenNotebook(nbId)
            }
            DriveFileKind.IMAGE -> {
                val title = file.name.substringBeforeLast('.').ifBlank { "Imagen de Drive" }
                val nbId = notebookRepository.createNotebookFromImageUri(title, Uri.fromFile(localFile))
                driveDao.upsertFile(
                    file.copy(
                        localFilePath = localFile.absolutePath,
                        localThumbnailPath = localFile.absolutePath,
                        linkedNotebookId = nbId,
                        syncStatus = DriveFileSyncStatus.SYNCED.name,
                        localModifiedAt = System.currentTimeMillis(),
                        lastError = ""
                    )
                )
                return DriveOpenTarget.OpenNotebook(nbId)
            }
            else -> {
                val format = when (kind) {
                    DriveFileKind.PDF -> DocumentFormat.PDF
                    DriveFileKind.DOCX -> DocumentFormat.DOCX
                    DriveFileKind.EPUB -> DocumentFormat.EPUB
                    DriveFileKind.PPTX -> DocumentFormat.PPTX
                    DriveFileKind.TXT -> DocumentFormat.TXT
                    DriveFileKind.FB2 -> DocumentFormat.FB2
                    else -> DocumentFormat.fromExtension(localFile.extension)
                        ?: throw DriveApiException(415, "Formato no soportado para lectura directa: ${file.name}")
                }
                val parsed = DocumentParser.parse(appContext, localFile, format)
                val cleanTitle = parsed.title.ifBlank { file.name.substringBeforeLast('.') }
                val coverPath = CoverManager.generateOrExtractCover(
                    context = appContext,
                    sourceFile = localFile,
                    format = format,
                    title = cleanTitle,
                    author = parsed.author,
                    accentColorHex = 0xFF2563EBL
                )
                val parsedUnits = when {
                    parsed.pdfPageCount > 0 -> parsed.pdfPageCount
                    parsed.slides.isNotEmpty() -> parsed.slides.size
                    else -> parsed.chapters.size.coerceAtLeast(1)
                }
                val existingDoc = if (file.linkedDocumentId > 0L) folioRepository.getDocumentById(file.linkedDocumentId) else null
                val docId = if (existingDoc != null) {
                    folioRepository.insertDocument(
                        existingDoc.copy(
                            title = cleanTitle,
                            filePath = localFile.absolutePath,
                            coverImagePath = coverPath,
                            totalUnits = parsedUnits,
                            lastOpenedAt = System.currentTimeMillis()
                        )
                    )
                } else {
                    folioRepository.insertDocument(
                        DocumentEntity(
                            title = cleanTitle,
                            author = parsed.author.ifBlank { "Google Drive" },
                            format = format.name,
                            filePath = localFile.absolutePath,
                            coverImagePath = coverPath,
                            coverColorHex = 0xFF2563EBL,
                            badgeTag = "DRIVE",
                            totalUnits = parsedUnits,
                            lastOpenedAt = System.currentTimeMillis()
                        )
                    )
                }
                driveDao.upsertFile(
                    file.copy(
                        localFilePath = localFile.absolutePath,
                        localThumbnailPath = coverPath.ifBlank { file.localThumbnailPath },
                        linkedDocumentId = docId,
                        syncStatus = DriveFileSyncStatus.SYNCED.name,
                        localModifiedAt = System.currentTimeMillis(),
                        lastError = ""
                    )
                )
                runCatching { onLocalBookImportedCallback?.invoke(docId) }
                return DriveOpenTarget.OpenDocument(docId)
            }
        }
    }

    /**
     * Deletes ONLY the local downloaded copy to reclaim storage; leaves the Drive file untouched.
     */
    suspend fun freeLocalSpace(file: DriveFileEntity): Long = withContext(Dispatchers.IO) {
        var reclaimed = 0L
        if (file.localFilePath.isNotBlank()) {
            val f = File(file.localFilePath)
            if (f.exists()) {
                reclaimed = f.length()
                runCatching { f.delete() }
            }
        }
        driveDao.clearLocalCopy(file.driveFileId)
        postStatus("Copia local eliminada (${DriveFolderLinkParser.formatBytes(reclaimed)} liberados). Tu archivo sigue en Drive.")
        reclaimed
    }

    // ─── Uploading, Syncing, Renaming, Moving, Deleting & Offline Queue ───────

    suspend fun syncDocumentToDrive(
        documentId: Long,
        targetSourceId: Long? = null,
        targetFolderId: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val doc = folioRepository.getDocumentById(documentId)
            ?: return@withContext Result.failure(DriveApiException(404, "Documento local no encontrado."))
        val localFile = File(doc.filePath)
        if (!localFile.exists()) {
            return@withContext Result.failure(DriveApiException(404, "El archivo del libro ya no existe en el dispositivo."))
        }
        var source = targetSourceId?.let { driveDao.getSourceById(it) } ?: getPreferredBooksSource()
        if (source == null && vault.authSnapshot.value.isSignedIn) {
            ensureLumaWorkspaceProvisioned()
            source = getPreferredBooksSource()
        }
        if (source == null) {
            return@withContext Result.failure(
                DriveApiException(400, "Conecta tu Google Drive para guardar en LUMA/Libros.")
            )
        }
        if (vault.getWorkspaceSnapshot().isReadOnlySource(source.folderId)) {
            return@withContext Result.failure(
                DriveApiException(403, "Esta carpeta adicional es de solo lectura. Guarda tus libros en LUMA/Libros.")
            )
        }
        val folderId = targetFolderId?.takeIf { it.isNotBlank() } ?: source.folderId
        val linked = driveDao.getFileByLinkedDocumentId(documentId)
        val ext = doc.format.lowercase()
        val remoteName = if (doc.title.lowercase().endsWith(".$ext")) doc.title else "${doc.title}.$ext"
        val mime = mimeForFormat(doc.format)

        if (!_isOnline.value) {
            enqueuePendingTask(
                DriveSyncTaskEntity(
                    action = DriveSyncAction.UPLOAD_DOCUMENT.name,
                    driveFileId = linked?.driveFileId.orEmpty(),
                    sourceId = source.id,
                    targetFolderId = folderId,
                    localFilePath = localFile.absolutePath,
                    localDocumentId = documentId,
                    displayName = remoteName,
                    mimeType = mime
                )
            )
            linked?.let { driveDao.updateFileSyncStatus(it.driveFileId, DriveFileSyncStatus.PENDING_UPLOAD.name) }
            postStatus("Sin internet: '$remoteName' quedó en cola para sincronizar automáticamente")
            return@withContext Result.success(Unit)
        }

        uploadNowInternal(
            localFile = localFile,
            remoteName = remoteName,
            mimeType = mime,
            sourceId = source.id,
            parentFolderId = folderId,
            existingFile = linked,
            linkedDocumentId = documentId,
            linkedNotebookId = 0L,
            localThumbPath = doc.coverImagePath
        )
    }

    suspend fun syncNotebookToDrive(
        notebookId: Long,
        targetSourceId: Long? = null,
        targetFolderId: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val nb = notebookRepository.getNotebook(notebookId)
            ?: return@withContext Result.failure(DriveApiException(404, "Cuaderno local no encontrado."))
        var source = targetSourceId?.let { driveDao.getSourceById(it) } ?: getPreferredNotebooksSource()
        if (source == null && vault.authSnapshot.value.isSignedIn) {
            ensureLumaWorkspaceProvisioned()
            source = getPreferredNotebooksSource()
        }
        if (source == null) {
            return@withContext Result.failure(
                DriveApiException(400, "Conecta tu Google Drive para guardar en LUMA/Cuadernos.")
            )
        }
        if (vault.getWorkspaceSnapshot().isReadOnlySource(source.folderId)) {
            return@withContext Result.failure(
                DriveApiException(403, "Esta carpeta adicional es de solo lectura. Guarda tus cuadernos en LUMA/Cuadernos.")
            )
        }
        val folderId = targetFolderId?.takeIf { it.isNotBlank() } ?: source.folderId
        val linked = driveDao.getFileByLinkedNotebookId(notebookId)

        val pkgDir = File(appContext.filesDir, "drive_cache/notebooks").apply { mkdirs() }
        val safeTitle = DriveFolderLinkParser.sanitizeLocalFileName(nb.title, fallback = "Cuaderno")
        val pkgFile = File(pkgDir, "notebook_${notebookId}.luma")
        LumaNotebookPackager.exportNotebookPackage(appContext, db.notebookDao(), notebookId, pkgFile)
        val remoteName = "$safeTitle.luma"

        if (!_isOnline.value) {
            enqueuePendingTask(
                DriveSyncTaskEntity(
                    action = DriveSyncAction.UPLOAD_NOTEBOOK.name,
                    driveFileId = linked?.driveFileId.orEmpty(),
                    sourceId = source.id,
                    targetFolderId = folderId,
                    localFilePath = pkgFile.absolutePath,
                    localNotebookId = notebookId,
                    displayName = remoteName,
                    mimeType = DriveFileKind.LUMA_MIME
                )
            )
            linked?.let { driveDao.updateFileSyncStatus(it.driveFileId, DriveFileSyncStatus.PENDING_UPLOAD.name) }
            postStatus("Sin internet: cuaderno '${nb.title}' en cola para subir al volver la conexión")
            return@withContext Result.success(Unit)
        }

        uploadNowInternal(
            localFile = pkgFile,
            remoteName = remoteName,
            mimeType = DriveFileKind.LUMA_MIME,
            sourceId = source.id,
            parentFolderId = folderId,
            existingFile = linked,
            linkedDocumentId = 0L,
            linkedNotebookId = notebookId,
            localThumbPath = nb.coverImagePath
        )
    }

    suspend fun syncDriveFile(file: DriveFileEntity): Result<Unit> = withContext(Dispatchers.IO) {
        if (file.linkedNotebookId > 0L) {
            return@withContext syncNotebookToDrive(file.linkedNotebookId, file.sourceId, file.parentFolderId)
        }
        if (file.linkedDocumentId > 0L) {
            return@withContext syncDocumentToDrive(file.linkedDocumentId, file.sourceId, file.parentFolderId)
        }
        if (file.isDownloadedLocally) {
            return@withContext uploadNowInternal(
                localFile = File(file.localFilePath),
                remoteName = file.name,
                mimeType = file.mimeType,
                sourceId = file.sourceId,
                parentFolderId = file.parentFolderId,
                existingFile = file,
                linkedDocumentId = file.linkedDocumentId,
                linkedNotebookId = file.linkedNotebookId,
                localThumbPath = file.localThumbnailPath
            )
        }
        refreshFolder(file.sourceId, file.parentFolderId, loadMore = false).map { Unit }
    }

    private suspend fun uploadNowInternal(
        localFile: File,
        remoteName: String,
        mimeType: String,
        sourceId: Long,
        parentFolderId: String,
        existingFile: DriveFileEntity?,
        linkedDocumentId: Long,
        linkedNotebookId: Long,
        localThumbPath: String,
        ignoreConflict: Boolean = false
    ): Result<Unit> {
        // Conflict detection: if updating an existing Drive file and remote changed since our last sync
        if (!ignoreConflict && existingFile != null && existingFile.driveFileId.isNotBlank()) {
            val remoteMeta = runCatching { apiClient.getFileMetadata(existingFile.driveFileId) }.getOrNull()
            if (remoteMeta != null && existingFile.modifiedTimeMs > 0L && remoteMeta.modifiedTimeMs > existingFile.modifiedTimeMs + 2000L) {
                driveDao.updateFileSyncStatus(existingFile.driveFileId, DriveFileSyncStatus.CONFLICT.name)
                _activeConflict.value = DriveConflictItem(
                    driveFileId = existingFile.driveFileId,
                    fileName = remoteName,
                    sourceId = sourceId,
                    parentFolderId = parentFolderId,
                    localModifiedMs = localFile.lastModified(),
                    remoteModifiedMs = remoteMeta.modifiedTimeMs,
                    localFilePath = localFile.absolutePath,
                    linkedDocumentId = linkedDocumentId,
                    linkedNotebookId = linkedNotebookId
                )
                postStatus("Conflicto detectado en '$remoteName': elige qué versión conservar")
                return Result.success(Unit)
            }
        }

        existingFile?.let { driveDao.updateFileSyncStatus(it.driveFileId, DriveFileSyncStatus.UPLOADING.name) }
        _activeTransfer.value = DriveTransferProgress(
            transferId = existingFile?.driveFileId ?: remoteName,
            fileName = remoteName,
            isUpload = true,
            bytesTransferred = 0L,
            totalBytes = localFile.length(),
            speedBytesPerSec = 0L
        )
        return try {
            val remote = apiClient.uploadFileResumable(
                localFile = localFile,
                remoteName = remoteName,
                mimeType = mimeType,
                parentFolderId = parentFolderId,
                existingDriveFileId = existingFile?.driveFileId?.takeIf { it.isNotBlank() },
                onProgress = { uploaded, total, speed ->
                    _activeTransfer.value = DriveTransferProgress(
                        transferId = existingFile?.driveFileId ?: remoteName,
                        fileName = remoteName,
                        isUpload = true,
                        bytesTransferred = uploaded,
                        totalBytes = total,
                        speedBytesPerSec = speed
                    )
                }
            )
            _activeTransfer.value = null
            driveDao.upsertFile(
                DriveFileEntity(
                    driveFileId = remote.id,
                    sourceId = sourceId,
                    parentFolderId = parentFolderId,
                    name = remote.name,
                    mimeType = remote.mimeType,
                    sizeBytes = remote.sizeBytes.takeIf { it > 0L } ?: localFile.length(),
                    modifiedTimeMs = remote.modifiedTimeMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    md5Checksum = remote.md5Checksum,
                    thumbnailLink = remote.thumbnailLink,
                    localFilePath = localFile.absolutePath,
                    localThumbnailPath = localThumbPath,
                    linkedDocumentId = linkedDocumentId,
                    linkedNotebookId = linkedNotebookId,
                    syncStatus = DriveFileSyncStatus.SYNCED.name,
                    localModifiedAt = System.currentTimeMillis(),
                    lastError = ""
                )
            )
            postStatus("'$remoteName' sincronizado con Google Drive")
            Result.success(Unit)
        } catch (e: DriveApiException) {
            _activeTransfer.value = null
            if (e.isOffline) {
                enqueuePendingTask(
                    DriveSyncTaskEntity(
                        action = if (linkedNotebookId > 0L) DriveSyncAction.UPLOAD_NOTEBOOK.name else DriveSyncAction.UPLOAD_DOCUMENT.name,
                        driveFileId = existingFile?.driveFileId.orEmpty(),
                        sourceId = sourceId,
                        targetFolderId = parentFolderId,
                        localFilePath = localFile.absolutePath,
                        localDocumentId = linkedDocumentId,
                        localNotebookId = linkedNotebookId,
                        displayName = remoteName,
                        mimeType = mimeType
                    )
                )
                existingFile?.let { driveDao.updateFileSyncStatus(it.driveFileId, DriveFileSyncStatus.PENDING_UPLOAD.name) }
            } else {
                existingFile?.let { driveDao.updateFileSyncStatus(it.driveFileId, DriveFileSyncStatus.ERROR.name, e.userMessage) }
            }
            postStatus(e.userMessage)
            Result.failure(e)
        }
    }

    suspend fun resolveConflict(conflict: DriveConflictItem, resolution: DriveConflictResolution) = withContext(Dispatchers.IO) {
        _activeConflict.value = null
        val current = driveDao.getFileById(conflict.driveFileId) ?: return@withContext
        when (resolution) {
            DriveConflictResolution.KEEP_LOCAL -> {
                val localFile = File(conflict.localFilePath)
                if (localFile.exists()) {
                    uploadNowInternal(
                        localFile = localFile,
                        remoteName = conflict.fileName,
                        mimeType = current.mimeType,
                        sourceId = conflict.sourceId,
                        parentFolderId = conflict.parentFolderId,
                        existingFile = current,
                        linkedDocumentId = conflict.linkedDocumentId,
                        linkedNotebookId = conflict.linkedNotebookId,
                        localThumbPath = current.localThumbnailPath,
                        ignoreConflict = true
                    )
                }
            }
            DriveConflictResolution.KEEP_REMOTE -> {
                // Clear local copy so downloadAndOpenFile pulls fresh remote version
                driveDao.clearLocalCopy(current.driveFileId)
                downloadAndOpenFile(current.copy(localFilePath = "", syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name))
                postStatus("Versión de Google Drive restaurada")
            }
            DriveConflictResolution.KEEP_BOTH -> {
                val localFile = File(conflict.localFilePath)
                if (localFile.exists()) {
                    val base = conflict.fileName.substringBeforeLast('.')
                    val ext = conflict.fileName.substringAfterLast('.', "")
                    val renamed = if (ext.isNotEmpty() && base != conflict.fileName) {
                        "$base (copia local).$ext"
                    } else "${conflict.fileName} (copia local)"
                    uploadNowInternal(
                        localFile = localFile,
                        remoteName = renamed,
                        mimeType = current.mimeType,
                        sourceId = conflict.sourceId,
                        parentFolderId = conflict.parentFolderId,
                        existingFile = null,
                        linkedDocumentId = conflict.linkedDocumentId,
                        linkedNotebookId = conflict.linkedNotebookId,
                        localThumbPath = current.localThumbnailPath,
                        ignoreConflict = true
                    )
                    driveDao.updateFileSyncStatus(current.driveFileId, DriveFileSyncStatus.SYNCED.name)
                    postStatus("Ambas versiones conservadas ('$renamed')")
                }
            }
        }
    }

    fun dismissConflictDialog() {
        _activeConflict.value = null
    }

    suspend fun renameRemoteFile(file: DriveFileEntity, newName: String): Result<Unit> = withContext(Dispatchers.IO) {
        val clean = newName.trim()
        if (clean.isEmpty()) return@withContext Result.success(Unit)
        if (!_isOnline.value) {
            enqueuePendingTask(
                DriveSyncTaskEntity(
                    action = DriveSyncAction.RENAME_REMOTE.name,
                    driveFileId = file.driveFileId,
                    sourceId = file.sourceId,
                    targetFolderId = file.parentFolderId,
                    displayName = clean
                )
            )
            driveDao.upsertFile(file.copy(name = clean, syncStatus = DriveFileSyncStatus.PENDING_UPLOAD.name))
            postStatus("Renombrado en cola para cuando vuelva internet")
            return@withContext Result.success(Unit)
        }
        runCatching {
            val updated = apiClient.renameFile(file.driveFileId, clean)
            driveDao.upsertFile(
                file.copy(
                    name = updated.name,
                    modifiedTimeMs = updated.modifiedTimeMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                )
            )
            postStatus("Renombrado a '${updated.name}'")
        }.onFailure { err ->
            postStatus((err as? DriveApiException)?.userMessage ?: "No se pudo renombrar en Drive")
        }
    }

    suspend fun moveRemoteFile(file: DriveFileEntity, destinationSource: DriveSourceEntity): Result<Unit> = withContext(Dispatchers.IO) {
        if (vault.getWorkspaceSnapshot().isReadOnlySource(destinationSource.folderId)) {
            val err = DriveApiException(403, "Las carpetas adicionales son de solo lectura. Mueve archivos hacia LUMA/.")
            postStatus(err.userMessage)
            return@withContext Result.failure(err)
        }
        if (!_isOnline.value) {
            enqueuePendingTask(
                DriveSyncTaskEntity(
                    action = DriveSyncAction.MOVE_REMOTE.name,
                    driveFileId = file.driveFileId,
                    sourceId = destinationSource.id,
                    targetFolderId = destinationSource.folderId,
                    previousFolderId = file.parentFolderId,
                    displayName = file.name
                )
            )
            driveDao.upsertFile(
                file.copy(
                    sourceId = destinationSource.id,
                    parentFolderId = destinationSource.folderId,
                    syncStatus = DriveFileSyncStatus.PENDING_UPLOAD.name
                )
            )
            postStatus("Movimiento a '${destinationSource.name}' en cola offline")
            return@withContext Result.success(Unit)
        }
        runCatching {
            apiClient.moveFile(file.driveFileId, destinationSource.folderId, file.parentFolderId)
            driveDao.upsertFile(
                file.copy(
                    sourceId = destinationSource.id,
                    parentFolderId = destinationSource.folderId
                )
            )
            postStatus("Movido a '${destinationSource.name}'")
        }.onFailure { err ->
            postStatus((err as? DriveApiException)?.userMessage ?: "No se pudo mover en Drive")
        }
    }

    suspend fun deleteRemoteFile(file: DriveFileEntity): Result<Unit> = withContext(Dispatchers.IO) {
        if (!_isOnline.value) {
            enqueuePendingTask(
                DriveSyncTaskEntity(
                    action = DriveSyncAction.DELETE_REMOTE.name,
                    driveFileId = file.driveFileId,
                    sourceId = file.sourceId,
                    displayName = file.name
                )
            )
            driveDao.deleteFileById(file.driveFileId)
            postStatus("Eliminación de Drive en cola offline")
            return@withContext Result.success(Unit)
        }
        runCatching {
            apiClient.deleteFile(file.driveFileId)
            if (file.localFilePath.isNotBlank()) {
                runCatching { File(file.localFilePath).delete() }
            }
            driveDao.deleteFileById(file.driveFileId)
            postStatus("'${file.name}' eliminado de Google Drive")
        }.onFailure { err ->
            postStatus((err as? DriveApiException)?.userMessage ?: "No se pudo eliminar de Drive")
        }
    }

    /**
     * Drains all pending offline tasks and refreshes enabled Drive folders.
     */
    suspend fun syncAllNow() = withContext(Dispatchers.IO) {
        if (!vault.authSnapshot.value.isSignedIn) {
            postStatus("Inicia sesión con Google para sincronizar con LUMA/.")
            return@withContext
        }
        if (!_isOnline.value) {
            postStatus("Sin conexión a internet. Tus cambios siguen seguros en la cola local.")
            return@withContext
        }
        _isSyncing.value = true
        try {
            val ws = ensureLumaWorkspaceProvisioned(forceRefresh = false).getOrNull()
            processSyncQueue()
            if (ws != null) {
                syncSeriesAndConfigMetadata(ws)
            }
            runCatching { profileSyncCoordinator?.invoke("manual_sync") }
            refreshAllEnabledSources()
        } finally {
            _isSyncing.value = false
        }
    }

    suspend fun processSyncQueue() = withContext(Dispatchers.IO) {
        if (!_isOnline.value) return@withContext
        val tasks = driveDao.getSyncQueueOnce()
        if (tasks.isEmpty()) return@withContext
        _isSyncing.value = true
        try {
            for (task in tasks) {
                val action = runCatching { DriveSyncAction.valueOf(task.action) }.getOrNull() ?: continue
                val res = when (action) {
                    DriveSyncAction.UPLOAD_DOCUMENT -> {
                        if (task.localDocumentId > 0L) {
                            syncDocumentToDrive(task.localDocumentId, task.sourceId, task.targetFolderId)
                        } else Result.success(Unit)
                    }
                    DriveSyncAction.UPLOAD_NOTEBOOK -> {
                        if (task.localNotebookId > 0L) {
                            syncNotebookToDrive(task.localNotebookId, task.sourceId, task.targetFolderId)
                        } else Result.success(Unit)
                    }
                    DriveSyncAction.RENAME_REMOTE -> {
                        runCatching { apiClient.renameFile(task.driveFileId, task.displayName); Unit }
                    }
                    DriveSyncAction.MOVE_REMOTE -> {
                        runCatching { apiClient.moveFile(task.driveFileId, task.targetFolderId, task.previousFolderId); Unit }
                    }
                    DriveSyncAction.DELETE_REMOTE -> {
                        runCatching { apiClient.deleteFile(task.driveFileId); Unit }
                    }
                }
                if (res.isSuccess) {
                    driveDao.deleteSyncTask(task.taskId)
                } else {
                    val errMsg = res.exceptionOrNull()?.localizedMessage ?: "Error de sincronización"
                    driveDao.markSyncTaskError(task.taskId, errMsg)
                    if ((res.exceptionOrNull() as? DriveApiException)?.isOffline == true) break
                }
            }
        } finally {
            _isSyncing.value = false
        }
    }

    private suspend fun enqueuePendingTask(task: DriveSyncTaskEntity) {
        driveDao.enqueueSyncTask(task)
    }

    private fun canAutoSyncNow(): Boolean {
        if (!_isOnline.value || !vault.authSnapshot.value.isSignedIn) return false
        return when (vault.getSyncMode()) {
            DriveSyncMode.MANUAL -> false
            DriveSyncMode.WIFI_ONLY -> _isOnWifi.value
            DriveSyncMode.ALWAYS -> true
        }
    }

    private fun registerNetworkMonitor() {
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _isOnline.value = true
                    _isOnWifi.value = checkWifiNow()
                    if (canAutoSyncNow()) {
                        scope.launch { processSyncQueue() }
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val hasNet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    _isOnline.value = hasNet
                    _isOnWifi.value = wifi
                    if (hasNet && canAutoSyncNow()) {
                        scope.launch { processSyncQueue() }
                    }
                }

                override fun onLost(network: Network) {
                    _isOnline.value = checkOnlineNow()
                    _isOnWifi.value = checkWifiNow()
                }
            })
        }
    }

    @VisibleForTesting
    internal fun setNetworkStateForTest(online: Boolean, wifi: Boolean = online) {
        _isOnline.value = online
        _isOnWifi.value = wifi
    }

    private fun checkOnlineNow(): Boolean {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    private fun checkWifiNow(): Boolean {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrDefault(false)
    }

    private fun resolveExpectedExtension(file: DriveFileEntity): String = when (file.kind) {
        DriveFileKind.PDF -> ".pdf"
        DriveFileKind.DOCX -> ".docx"
        DriveFileKind.EPUB -> ".epub"
        DriveFileKind.PPTX -> ".pptx"
        DriveFileKind.TXT -> ".txt"
        DriveFileKind.FB2 -> ".fb2"
        DriveFileKind.LUMA_NOTEBOOK -> ".luma"
        else -> ""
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

    internal data class SeriesMemberDto(val title: String, val format: String)

    internal data class SeriesPlaylistDto(
        val name: String,
        val description: String,
        val accentColorHex: Long,
        val createdAt: Long,
        val members: List<SeriesMemberDto>
    )

    companion object {
        private const val ROLE_ROOT = "luma_root"
        private const val ROLE_LIBROS = "luma_libros"
        private const val ROLE_CUADERNOS = "luma_cuadernos"
        private const val ROLE_SERIES = "luma_series"
        private const val ROLE_CONFIG = "luma_config"
        private const val WORKSPACE_BOOKS_SOURCE_NAME = "LUMA · Libros"
        private const val WORKSPACE_NOTEBOOKS_SOURCE_NAME = "LUMA · Cuadernos"

        @Volatile
        private var INSTANCE: DriveRepository? = null

        fun getInstance(context: Context): DriveRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: DriveRepository(context.applicationContext).also { INSTANCE = it }
            }
        }

        @VisibleForTesting
        internal fun createForTesting(context: Context, httpClient: OkHttpClient): DriveRepository {
            return DriveRepository(context.applicationContext, httpClient)
        }

        internal fun normalizeBookKey(title: String, format: String): String {
            return "${title.trim().lowercase()}::${format.trim().uppercase()}"
        }

        internal fun decodeSeriesJson(raw: String): List<SeriesPlaylistDto> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val root = JSONObject(raw)
                val arr = root.optJSONArray("playlists") ?: return@runCatching emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim()
                        if (name.isBlank()) continue
                        val membersArr = obj.optJSONArray("members")
                        val members = buildList {
                            if (membersArr != null) {
                                for (m in 0 until membersArr.length()) {
                                    val mo = membersArr.optJSONObject(m) ?: continue
                                    val t = mo.optString("title").trim()
                                    val f = mo.optString("format").trim().uppercase()
                                    if (t.isNotBlank()) add(SeriesMemberDto(t, f))
                                }
                            }
                        }
                        add(
                            SeriesPlaylistDto(
                                name = name,
                                description = obj.optString("description", ""),
                                accentColorHex = obj.optLong("accentColorHex", 0xFF2B64F5L),
                                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                                members = members
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

        internal fun encodeSeriesSnapshot(
            localPlaylists: List<PlaylistEntity>,
            localRefs: List<PlaylistDocumentCrossRef>,
            localDocs: List<com.example.data.local.LibraryDocumentItem>,
            remotePlaylists: List<SeriesPlaylistDto>
        ): JSONObject {
            val docsById = localDocs.associateBy { it.id }
            val remoteByName = remotePlaylists.associateBy { it.name.trim().lowercase() }
            val merged = LinkedHashMap<String, SeriesPlaylistDto>()

            for (pl in localPlaylists.sortedBy { it.name.lowercase() }) {
                val key = pl.name.trim().lowercase()
                val localMembers = localRefs
                    .filter { it.playlistId == pl.id }
                    .mapNotNull { docsById[it.documentId] }
                    .map { SeriesMemberDto(it.title.trim(), it.format.trim().uppercase()) }
                val remoteMembers = remoteByName[key]?.members.orEmpty()
                val combinedMembers = (localMembers + remoteMembers)
                    .distinctBy { normalizeBookKey(it.title, it.format) }
                    .sortedBy { normalizeBookKey(it.title, it.format) }
                merged[key] = SeriesPlaylistDto(
                    name = pl.name.trim(),
                    description = pl.description,
                    accentColorHex = pl.accentColorHex,
                    createdAt = pl.createdAt,
                    members = combinedMembers
                )
            }
            for (rp in remotePlaylists.sortedBy { it.name.lowercase() }) {
                val key = rp.name.trim().lowercase()
                if (key !in merged) {
                    merged[key] = rp.copy(
                        members = rp.members
                            .distinctBy { normalizeBookKey(it.title, it.format) }
                            .sortedBy { normalizeBookKey(it.title, it.format) }
                    )
                }
            }
            return encodeSeriesSnapshotFromModels(merged.values.toList())
        }

        internal fun encodeSeriesSnapshotFromModels(playlists: List<SeriesPlaylistDto>): JSONObject {
            val arr = JSONArray()
            playlists.sortedBy { it.name.lowercase() }.forEach { pl ->
                val membersArr = JSONArray()
                pl.members.forEach { m ->
                    membersArr.put(
                        JSONObject()
                            .put("title", m.title)
                            .put("format", m.format)
                    )
                }
                arr.put(
                    JSONObject()
                        .put("name", pl.name)
                        .put("description", pl.description)
                        .put("accentColorHex", pl.accentColorHex)
                        .put("createdAt", pl.createdAt)
                        .put("members", membersArr)
                )
            }
            return JSONObject()
                .put("schemaVersion", 1)
                .put("updatedAtMs", System.currentTimeMillis())
                .put("playlists", arr)
        }

        /**
         * Encodes non-secret reader & sync preferences into `LUMA/config.json`.
         * Strictly omits API keys, tokens, and device-only flags.
         */
        internal fun encodeConfigJson(
            prefs: ReaderPreferences,
            syncMode: DriveSyncMode,
            updatedAtMs: Long
        ): String {
            return buildConfigPayloadObject(prefs, syncMode)
                .put("schemaVersion", 1)
                .put("updatedAtMs", updatedAtMs)
                .toString(2)
        }

        internal fun computeConfigPayloadHash(
            prefs: ReaderPreferences,
            syncMode: DriveSyncMode
        ): String {
            val canonical = buildConfigPayloadObject(prefs, syncMode).toString()
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        internal fun buildConfigPayloadObject(
            prefs: ReaderPreferences,
            syncMode: DriveSyncMode
        ): JSONObject {
            return JSONObject().apply {
                put("syncMode", syncMode.name)
                put("theme", prefs.theme.name)
                put("useSystemFont", prefs.useSystemFont)
                put("font", prefs.font.name)
                put("fontSizeSp", prefs.fontSizeSp.toDouble())
                put("lineHeightMultiplier", prefs.lineHeightMultiplier.toDouble())
                put("horizontalMarginDp", prefs.horizontalMarginDp.toDouble())
                put("textAlign", prefs.textAlign.name)
                put("pageAnimation", prefs.pageAnimation.name)
                put("menuStyle", prefs.menuStyle.name)
                put("dockSide", prefs.dockSide.name)
                put("dockYFraction", prefs.dockYFraction.toDouble())
                put("dockScale", prefs.dockScale.toDouble())
                put("showMinimalFooter", prefs.showMinimalFooter)
                put("tapZonesEnabled", prefs.tapZonesEnabled)
                put("pdfNightFilter", prefs.pdfNightFilter)
                put("autoOcrPdf", prefs.autoOcrPdf)
                put("warmFilterStrength", prefs.warmFilterStrength.toDouble())
                put("nightModeEnabled", prefs.nightModeEnabled)
                put("nightAutoSchedule", prefs.nightAutoSchedule)
                put("nightStartHour", prefs.nightStartHour)
                put("nightEndHour", prefs.nightEndHour)
                put("preferredDayTheme", prefs.preferredDayTheme.name)
                put("preferredNightTheme", prefs.preferredNightTheme.name)
                put("nightTextDimming", prefs.nightTextDimming.toDouble())
                put("autoHideReaderChromeEnabled", prefs.autoHideReaderChromeEnabled)
                put("autoHideReaderChromeDelaySec", prefs.autoHideReaderChromeDelaySec)
                put("autoHideFadeSpeedMs", prefs.autoHideFadeSpeedMs)
                put("autoHideNotebookChromeEnabled", prefs.autoHideNotebookChromeEnabled)
                put("autoHideNotebookChromeLandscapeOnly", prefs.autoHideNotebookChromeLandscapeOnly)
                put("autoHideNotebookChromeDelaySec", prefs.autoHideNotebookChromeDelaySec)
                put("autoHideNotebookFadeSpeedMs", prefs.autoHideNotebookFadeSpeedMs)
            }
        }

        internal fun decodeConfigIntoPreferences(
            json: JSONObject,
            base: ReaderPreferences,
            baseSyncMode: DriveSyncMode
        ): Pair<ReaderPreferences, DriveSyncMode> {
            fun <T : Enum<T>> parseEnum(key: String, values: Array<T>, fallback: T): T {
                val raw = json.optString(key)
                return values.firstOrNull { it.name == raw } ?: fallback
            }

            val updatedPrefs = base.copy(
                theme = parseEnum("theme", ReadingTheme.entries.toTypedArray(), base.theme),
                useSystemFont = json.optBoolean("useSystemFont", base.useSystemFont),
                font = parseEnum("font", ReaderFont.entries.toTypedArray(), base.font),
                fontSizeSp = json.optDouble("fontSizeSp", base.fontSizeSp.toDouble()).toFloat().coerceIn(14f, 28f),
                lineHeightMultiplier = json.optDouble("lineHeightMultiplier", base.lineHeightMultiplier.toDouble()).toFloat().coerceIn(1.2f, 2.2f),
                horizontalMarginDp = json.optDouble("horizontalMarginDp", base.horizontalMarginDp.toDouble()).toFloat().coerceIn(12f, 44f),
                textAlign = parseEnum("textAlign", TextAlignOption.entries.toTypedArray(), base.textAlign),
                pageAnimation = parseEnum("pageAnimation", PageAnimationMode.entries.toTypedArray(), base.pageAnimation),
                menuStyle = parseEnum("menuStyle", ReaderMenuStyle.entries.toTypedArray(), base.menuStyle),
                dockSide = parseEnum("dockSide", BookmarkDockSide.entries.toTypedArray(), base.dockSide),
                dockYFraction = json.optDouble("dockYFraction", base.dockYFraction.toDouble()).toFloat().coerceIn(0.14f, 0.86f),
                dockScale = json.optDouble("dockScale", base.dockScale.toDouble()).toFloat().coerceIn(0.85f, 1.35f),
                showMinimalFooter = json.optBoolean("showMinimalFooter", base.showMinimalFooter),
                tapZonesEnabled = json.optBoolean("tapZonesEnabled", base.tapZonesEnabled),
                pdfNightFilter = json.optBoolean("pdfNightFilter", base.pdfNightFilter),
                autoOcrPdf = json.optBoolean("autoOcrPdf", base.autoOcrPdf),
                warmFilterStrength = json.optDouble("warmFilterStrength", base.warmFilterStrength.toDouble()).toFloat().coerceIn(0f, 0.45f),
                nightModeEnabled = json.optBoolean("nightModeEnabled", base.nightModeEnabled),
                nightAutoSchedule = json.optBoolean("nightAutoSchedule", base.nightAutoSchedule),
                nightStartHour = json.optInt("nightStartHour", base.nightStartHour).coerceIn(0, 23),
                nightEndHour = json.optInt("nightEndHour", base.nightEndHour).coerceIn(0, 23),
                preferredDayTheme = parseEnum("preferredDayTheme", ReadingTheme.entries.toTypedArray(), base.preferredDayTheme),
                preferredNightTheme = parseEnum("preferredNightTheme", ReadingTheme.entries.toTypedArray(), base.preferredNightTheme),
                nightTextDimming = json.optDouble("nightTextDimming", base.nightTextDimming.toDouble()).toFloat().coerceIn(0f, 0.38f),
                autoHideReaderChromeEnabled = json.optBoolean("autoHideReaderChromeEnabled", base.autoHideReaderChromeEnabled),
                autoHideReaderChromeDelaySec = json.optInt("autoHideReaderChromeDelaySec", base.autoHideReaderChromeDelaySec).coerceIn(3, 60),
                autoHideFadeSpeedMs = json.optInt("autoHideFadeSpeedMs", base.autoHideFadeSpeedMs).coerceIn(80, 600),
                autoHideNotebookChromeEnabled = json.optBoolean("autoHideNotebookChromeEnabled", base.autoHideNotebookChromeEnabled),
                autoHideNotebookChromeLandscapeOnly = json.optBoolean("autoHideNotebookChromeLandscapeOnly", base.autoHideNotebookChromeLandscapeOnly),
                autoHideNotebookChromeDelaySec = json.optInt("autoHideNotebookChromeDelaySec", base.autoHideNotebookChromeDelaySec).coerceIn(3, 30),
                autoHideNotebookFadeSpeedMs = json.optInt("autoHideNotebookFadeSpeedMs", base.autoHideNotebookFadeSpeedMs).coerceIn(80, 600)
            )
            val syncMode = parseEnum("syncMode", DriveSyncMode.entries.toTypedArray(), baseSyncMode)
            return updatedPrefs to syncMode
        }
    }
}
