package com.example.core.cloud

import android.content.Intent
import com.example.drive.DriveRepository
import com.example.drive.RemoteDriveFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class CloudProviderId(val displayName: String, val isExperimental: Boolean = false) {
    GOOGLE_DRIVE("Google Drive"),
    ONEDRIVE("OneDrive"),
    TERABOX("Terabox", isExperimental = true)
}

/**
 * Normalized cloud user profile (internal userId = OIDC `sub` claim from Google/Microsoft).
 */
data class CloudUserProfile(
    val userId: String,
    val provider: CloudProviderId,
    val email: String,
    val displayName: String,
    val photoUrl: String = ""
)

data class CloudFileMetadata(
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long = 0L,
    val checksum: String = "",
    val modifiedTimeMs: Long = 0L,
    val parentId: String = "",
    val thumbnailUrl: String = "",
    val isFolder: Boolean = false
)

data class CloudFolderPage(
    val items: List<CloudFileMetadata>,
    val nextPageToken: String? = null
)

data class CloudChangeEvent(
    val fileId: String,
    val removed: Boolean,
    val metadata: CloudFileMetadata? = null
)

data class CloudChangesPage(
    val events: List<CloudChangeEvent>,
    val nextPageToken: String? = null,
    val newStartPageToken: String? = null
)

data class CloudUploadRequest(
    val localFile: File,
    val remoteName: String,
    val mimeType: String,
    val parentFolderId: String,
    val existingFileId: String? = null
)

data class CloudDeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val platform: String = "Android",
    val lastActiveAtMs: Long = System.currentTimeMillis(),
    val isCurrentDevice: Boolean = false,
    val appVersion: String = CloudPublicConfig.APP_BETA_VERSION
)

/**
 * Shared profile schema persisted in `appDataFolder/luma-profile.json` (and mirrored to `LUMA/`)
 * and merged item-by-item by timestamp (`updatedAt`) so up to 5 devices (PC + mobile) stay
 * synchronized without a proprietary backend.
 */
data class LumaCloudProfile(
    val schemaVersion: Int = 2,
    val userId: String = "",
    val updatedAtMs: Long = 0L,
    val displayName: String = "",
    val displayNameUpdatedAtMs: Long = 0L,
    val defaultProvider: String = CloudProviderId.GOOGLE_DRIVE.name,
    val defaultProviderUpdatedAtMs: Long = 0L,
    val autoSaveEnabled: Boolean = false,
    val autoSaveUpdatedAtMs: Long = 0L,
    val devices: List<CloudDeviceInfo> = emptyList(),
    val removedDevices: Map<String, Long> = emptyMap(),
    val books: List<LumaSyncedBook> = emptyList(),
    val bookmarks: List<LumaSyncedBookmark> = emptyList(),
    val highlights: List<LumaSyncedHighlight> = emptyList(),
    val playlists: List<LumaSyncedPlaylist> = emptyList(),
    val notebooks: List<LumaSyncedNotebook> = emptyList(),
    val favorites: Map<String, LumaSyncedFavorite> = emptyMap(),
    val favoriteFontIds: List<String> = emptyList(),
    val favoriteFontIdsUpdatedAtMs: Long = 0L,
    val configUpdatedAtMs: Long = 0L,
    val configJson: JSONObject? = null
) {
    fun toJson(): String = JSONObject().apply {
        val effectiveUpdated = maxOf(updatedAtMs, System.currentTimeMillis())
        put("schemaVersion", schemaVersion)
        put("userId", userId)
        put("updatedAtMs", effectiveUpdated)
        put("updatedAt", formatIsoTimestamp(effectiveUpdated))
        put("displayName", displayName)
        put("displayNameUpdatedAtMs", displayNameUpdatedAtMs)
        put("defaultProvider", defaultProvider)
        put("defaultProviderUpdatedAtMs", defaultProviderUpdatedAtMs)
        put("autoSaveEnabled", autoSaveEnabled)
        put("autoSaveUpdatedAtMs", autoSaveUpdatedAtMs)

        val arr = JSONArray()
        for (d in devices.take(CloudPublicConfig.MAX_SYNC_DEVICES)) {
            arr.put(JSONObject().apply {
                val cleanName = sanitizePlainText(d.deviceName, 60)
                val cleanVersion = sanitizePlainText(d.appVersion.ifBlank { CloudPublicConfig.APP_BETA_VERSION }, 32)
                val activeMs = d.lastActiveAtMs.takeIf { it > 0L } ?: effectiveUpdated
                // Canonical multiplatform keys (`id`, `name`, `appVersion`, `lastActive` ISO)
                put("id", d.deviceId)
                put("name", cleanName)
                put("appVersion", cleanVersion)
                put("lastActive", formatIsoTimestamp(activeMs))
                // Legacy / compatibility keys
                put("deviceId", d.deviceId)
                put("deviceName", cleanName)
                put("platform", sanitizePlainText(d.platform, 24))
                put("lastActiveAtMs", activeMs)
            })
        }
        put("devices", arr)

        if (removedDevices.isNotEmpty()) {
            val removedObj = JSONObject()
            removedDevices.entries
                .sortedByDescending { it.value }
                .take(40)
                .forEach { (id, ts) -> removedObj.put(id, ts) }
            put("removedDevices", removedObj)
        }

        if (books.isNotEmpty()) {
            put("books", JSONArray().apply { books.forEach { put(it.toJson()) } })
        }
        if (bookmarks.isNotEmpty()) {
            put("bookmarks", JSONArray().apply { bookmarks.forEach { put(it.toJson()) } })
        }
        if (highlights.isNotEmpty()) {
            put("highlights", JSONArray().apply { highlights.forEach { put(it.toJson()) } })
        }
        if (playlists.isNotEmpty()) {
            put("playlists", JSONArray().apply { playlists.forEach { put(it.toJson()) } })
        }
        if (notebooks.isNotEmpty()) {
            put("notebooks", JSONArray().apply { notebooks.forEach { put(it.toJson()) } })
        }
        if (favorites.isNotEmpty()) {
            val favObj = JSONObject()
            favorites.values.forEach { fav ->
                favObj.put(
                    fav.key,
                    JSONObject()
                        .put("isFavorite", fav.isFavorite)
                        .put("updatedAt", fav.updatedAt)
                )
            }
            put("favorites", favObj)
        }
        if (favoriteFontIds.isNotEmpty() || favoriteFontIdsUpdatedAtMs > 0L) {
            put("favoriteFontIds", JSONArray().apply { favoriteFontIds.forEach { put(it) } })
            put("favoriteFontIdsUpdatedAtMs", favoriteFontIdsUpdatedAtMs)
        }
        if (configJson != null) {
            val safeConfig = JSONObject(configJson.toString()).apply {
                remove("aiApiKey")
                remove("apiKey")
                remove("accessToken")
                remove("refreshToken")
            }
            put("config", safeConfig)
            put("configUpdatedAtMs", configUpdatedAtMs)
        }
    }.toString(2)

    companion object {
        fun merge(local: LumaCloudProfile, remote: LumaCloudProfile): LumaCloudProfile {
            val useRemoteName = remote.displayNameUpdatedAtMs > local.displayNameUpdatedAtMs &&
                remote.displayName.isNotBlank()
            val useRemoteProvider = remote.defaultProviderUpdatedAtMs > local.defaultProviderUpdatedAtMs
            val useRemoteAutoSave = remote.autoSaveUpdatedAtMs > local.autoSaveUpdatedAtMs

            // 1. Merge removed-device tombstones
            val mergedRemoved = LinkedHashMap<String, Long>()
            local.removedDevices.forEach { (id, ts) -> mergedRemoved[id] = ts }
            remote.removedDevices.forEach { (id, ts) ->
                val cur = mergedRemoved[id] ?: 0L
                if (ts > cur) mergedRemoved[id] = ts
            }

            // 2. Merge devices up to MAX_SYNC_DEVICES, respecting removal tombstones
            val mergedDevices = LinkedHashMap<String, CloudDeviceInfo>()
            (local.devices + remote.devices).forEach { dev ->
                val removedAt = mergedRemoved[dev.deviceId] ?: 0L
                if (removedAt > 0L && removedAt >= dev.lastActiveAtMs && !dev.isCurrentDevice) {
                    return@forEach
                }
                val prev = mergedDevices[dev.deviceId]
                if (prev == null || dev.lastActiveAtMs >= prev.lastActiveAtMs) {
                    val chosen = if (prev != null && prev.lastActiveAtMs > dev.lastActiveAtMs) prev else dev
                    mergedDevices[dev.deviceId] = chosen.copy(
                        deviceName = chosen.deviceName.ifBlank { prev?.deviceName ?: "Dispositivo" },
                        platform = chosen.platform.ifBlank { prev?.platform ?: "Android" },
                        appVersion = chosen.appVersion.ifBlank { prev?.appVersion ?: CloudPublicConfig.APP_BETA_VERSION },
                        isCurrentDevice = prev?.isCurrentDevice == true || dev.isCurrentDevice
                    )
                }
            }
            val topDevices = mergedDevices.values
                .sortedWith(
                    compareByDescending<CloudDeviceInfo> { it.isCurrentDevice }
                        .thenByDescending { it.lastActiveAtMs }
                )
                .take(CloudPublicConfig.MAX_SYNC_DEVICES)
                .sortedByDescending { it.lastActiveAtMs }

            // 3. Merge books by syncKey: latest metadata/deletion, and highest/most-recent reading progress
            val mergedBooks = LinkedHashMap<String, LumaSyncedBook>()
            (local.books + remote.books).forEach { item ->
                val prev = mergedBooks[item.syncKey]
                if (prev == null) {
                    mergedBooks[item.syncKey] = item
                } else {
                    val newer = if (item.effectiveTimestamp >= prev.effectiveTimestamp) item else prev
                    val older = if (newer === item) prev else item
                    val (bestProgress, bestUnit, bestProgressTs) = resolveReadingProgress(
                        localProgress = prev.progressPercent,
                        localUnit = prev.currentUnit,
                        localUpdatedAt = prev.updatedAt,
                        remoteProgress = item.progressPercent,
                        remoteUnit = item.currentUnit,
                        remoteUpdatedAt = item.updatedAt
                    )
                    val resolvedDriveId = newer.driveFileId.ifBlank { older.driveFileId }
                    mergedBooks[item.syncKey] = newer.copy(
                        currentUnit = if (newer.deletedAt > newer.updatedAt) newer.currentUnit else bestUnit,
                        progressPercent = if (newer.deletedAt > newer.updatedAt) newer.progressPercent else bestProgress,
                        driveFileId = resolvedDriveId,
                        fileSizeBytes = maxOf(prev.fileSizeBytes, item.fileSizeBytes),
                        lastOpenedAt = maxOf(prev.lastOpenedAt, item.lastOpenedAt),
                        addedAt = listOf(prev.addedAt, item.addedAt).filter { it > 0L }.minOrNull() ?: 0L,
                        updatedAt = maxOf(newer.updatedAt, bestProgressTs),
                        author = newer.author.ifBlank { older.author },
                        synopsis = newer.synopsis.ifBlank { older.synopsis },
                        genre = newer.genre.ifBlank { older.genre },
                        publisherYear = newer.publisherYear.ifBlank { older.publisherYear }
                    )
                }
            }

            // 4. Merge bookmarks by key
            val mergedBookmarks = LinkedHashMap<String, LumaSyncedBookmark>()
            (local.bookmarks + remote.bookmarks).forEach { bm ->
                val prev = mergedBookmarks[bm.key]
                if (prev == null || bm.effectiveTimestamp >= prev.effectiveTimestamp) {
                    mergedBookmarks[bm.key] = bm
                }
            }

            // 5. Merge highlights & notes by key
            val mergedHighlights = LinkedHashMap<String, LumaSyncedHighlight>()
            (local.highlights + remote.highlights).forEach { hl ->
                val prev = mergedHighlights[hl.key]
                if (prev == null || hl.effectiveTimestamp >= prev.effectiveTimestamp) {
                    mergedHighlights[hl.key] = hl
                }
            }

            // 6. Merge playlists/collections by key
            val mergedPlaylists = LinkedHashMap<String, LumaSyncedPlaylist>()
            (local.playlists + remote.playlists).forEach { pl ->
                val prev = mergedPlaylists[pl.key]
                if (prev == null) {
                    mergedPlaylists[pl.key] = pl
                } else {
                    val newer = if (pl.effectiveTimestamp >= prev.effectiveTimestamp) pl else prev
                    val older = if (newer === pl) prev else pl
                    val combinedMembers = if (newer.deletedAt > newer.updatedAt) {
                        emptyList()
                    } else if (kotlin.math.abs(newer.updatedAt - older.updatedAt) < 1_500L) {
                        (newer.memberBookKeys + older.memberBookKeys).distinct()
                    } else {
                        newer.memberBookKeys
                    }
                    mergedPlaylists[pl.key] = newer.copy(memberBookKeys = combinedMembers)
                }
            }

            // 7. Merge notebooks by syncKey
            val mergedNotebooks = LinkedHashMap<String, LumaSyncedNotebook>()
            (local.notebooks + remote.notebooks).forEach { nb ->
                val prev = mergedNotebooks[nb.syncKey]
                if (prev == null) {
                    mergedNotebooks[nb.syncKey] = nb
                } else {
                    val newer = if (nb.effectiveTimestamp >= prev.effectiveTimestamp) nb else prev
                    val older = if (newer === nb) prev else nb
                    mergedNotebooks[nb.syncKey] = newer.copy(
                        driveFileId = newer.driveFileId.ifBlank { older.driveFileId }
                    )
                }
            }

            // 8. Merge favorites map
            val mergedFavorites = LinkedHashMap<String, LumaSyncedFavorite>()
            (local.favorites.values + remote.favorites.values).forEach { fav ->
                val prev = mergedFavorites[fav.key]
                if (prev == null || fav.updatedAt >= prev.updatedAt) {
                    mergedFavorites[fav.key] = fav
                }
            }

            // 9. Merge favorite fonts & settings/themes
            val useRemoteFonts = remote.favoriteFontIdsUpdatedAtMs > local.favoriteFontIdsUpdatedAtMs
            val useRemoteConfig = remote.configJson != null &&
                (local.configJson == null || remote.configUpdatedAtMs > local.configUpdatedAtMs)

            return LumaCloudProfile(
                schemaVersion = maxOf(local.schemaVersion, remote.schemaVersion, 2),
                userId = local.userId.ifBlank { remote.userId },
                updatedAtMs = maxOf(local.updatedAtMs, remote.updatedAtMs),
                displayName = if (useRemoteName) remote.displayName else local.displayName,
                displayNameUpdatedAtMs = maxOf(local.displayNameUpdatedAtMs, remote.displayNameUpdatedAtMs),
                defaultProvider = if (useRemoteProvider) remote.defaultProvider else local.defaultProvider,
                defaultProviderUpdatedAtMs = maxOf(local.defaultProviderUpdatedAtMs, remote.defaultProviderUpdatedAtMs),
                autoSaveEnabled = if (useRemoteAutoSave) remote.autoSaveEnabled else local.autoSaveEnabled,
                autoSaveUpdatedAtMs = maxOf(local.autoSaveUpdatedAtMs, remote.autoSaveUpdatedAtMs),
                devices = topDevices,
                removedDevices = mergedRemoved,
                books = mergedBooks.values.toList(),
                bookmarks = mergedBookmarks.values.toList(),
                highlights = mergedHighlights.values.toList(),
                playlists = mergedPlaylists.values.toList(),
                notebooks = mergedNotebooks.values.toList(),
                favorites = mergedFavorites,
                favoriteFontIds = if (useRemoteFonts) remote.favoriteFontIds else local.favoriteFontIds,
                favoriteFontIdsUpdatedAtMs = maxOf(local.favoriteFontIdsUpdatedAtMs, remote.favoriteFontIdsUpdatedAtMs),
                configUpdatedAtMs = maxOf(local.configUpdatedAtMs, remote.configUpdatedAtMs),
                configJson = if (useRemoteConfig) remote.configJson else local.configJson
            )
        }

        fun fromJson(raw: String): LumaCloudProfile? = runCatching {
            val obj = JSONObject(raw)
            val devs = mutableListOf<CloudDeviceInfo>()
            val arr = obj.optJSONArray("devices")
            if (arr != null) {
                for (i in 0 until arr.length().coerceAtMost(20)) {
                    val d = arr.optJSONObject(i) ?: continue
                    val id = sanitizePlainText(d.optString("id").ifBlank { d.optString("deviceId") }, 80)
                    if (id.isNotBlank()) {
                        val rawName = d.optString("name").ifBlank { d.optString("deviceName", "Dispositivo") }
                        val parsedActive = parseIsoOrEpochTimestamp(d.opt("lastActiveAtMs"))
                            .takeIf { it > 0L }
                            ?: parseIsoOrEpochTimestamp(d.opt("lastActive"))
                        val rawPlatform = sanitizePlainText(d.optString("platform"), 24)
                        val inferredPlatform = rawPlatform.ifBlank {
                            val lower = rawName.lowercase()
                            when {
                                lower.contains("windows") -> "Windows"
                                lower.contains("mac") -> "macOS"
                                lower.contains("iphone") -> "iOS"
                                lower.contains("ipad") -> "iPadOS"
                                lower.contains("linux") -> "Linux"
                                else -> "Android"
                            }
                        }
                        devs += CloudDeviceInfo(
                            deviceId = id,
                            deviceName = sanitizePlainText(rawName, 60),
                            platform = inferredPlatform,
                            lastActiveAtMs = parsedActive,
                            appVersion = sanitizePlainText(
                                d.optString("appVersion", CloudPublicConfig.APP_BETA_VERSION),
                                32
                            )
                        )
                    }
                }
            }

            val removedMap = LinkedHashMap<String, Long>()
            obj.optJSONObject("removedDevices")?.let { rmObj ->
                val keys = rmObj.keys()
                while (keys.hasNext()) {
                    val k = sanitizePlainText(keys.next(), 80)
                    val ts = parseIsoOrEpochTimestamp(rmObj.opt(k))
                    if (k.isNotBlank() && ts > 0L) removedMap[k] = ts
                }
            }

            val booksList = buildList {
                val bArr = obj.optJSONArray("books") ?: return@buildList
                for (i in 0 until bArr.length()) {
                    bArr.optJSONObject(i)?.let { LumaSyncedBook.fromJson(it) }?.let(::add)
                }
            }
            val bookmarksList = buildList {
                val bmArr = obj.optJSONArray("bookmarks") ?: return@buildList
                for (i in 0 until bmArr.length()) {
                    bmArr.optJSONObject(i)?.let { LumaSyncedBookmark.fromJson(it) }?.let(::add)
                }
            }
            val highlightsList = buildList {
                val hArr = obj.optJSONArray("highlights") ?: return@buildList
                for (i in 0 until hArr.length()) {
                    hArr.optJSONObject(i)?.let { LumaSyncedHighlight.fromJson(it) }?.let(::add)
                }
            }
            val playlistsList = buildList {
                val pArr = obj.optJSONArray("playlists") ?: return@buildList
                for (i in 0 until pArr.length()) {
                    pArr.optJSONObject(i)?.let { LumaSyncedPlaylist.fromJson(it) }?.let(::add)
                }
            }
            val notebooksList = buildList {
                val nArr = obj.optJSONArray("notebooks") ?: return@buildList
                for (i in 0 until nArr.length()) {
                    nArr.optJSONObject(i)?.let { LumaSyncedNotebook.fromJson(it) }?.let(::add)
                }
            }
            val favoritesMap = LinkedHashMap<String, LumaSyncedFavorite>()
            obj.optJSONObject("favorites")?.let { favObj ->
                val keys = favObj.keys()
                while (keys.hasNext()) {
                    val key = sanitizePlainText(keys.next(), 200)
                    val entry = favObj.optJSONObject(key) ?: continue
                    favoritesMap[key] = LumaSyncedFavorite(
                        key = key,
                        isFavorite = entry.optBoolean("isFavorite", true),
                        updatedAt = parseIsoOrEpochTimestamp(entry.opt("updatedAt"))
                    )
                }
            }
            val favFontIds = buildList {
                val fArr = obj.optJSONArray("favoriteFontIds") ?: return@buildList
                for (i in 0 until fArr.length().coerceAtMost(24)) {
                    val fid = sanitizePlainText(fArr.optString(i), 64)
                    if (fid.isNotBlank()) add(fid)
                }
            }.distinct()

            val cfgObj = obj.optJSONObject("config")?.let { rawCfg ->
                JSONObject(rawCfg.toString()).apply {
                    remove("aiApiKey")
                    remove("apiKey")
                    remove("accessToken")
                    remove("refreshToken")
                }
            }

            LumaCloudProfile(
                schemaVersion = obj.optInt("schemaVersion", 1),
                userId = sanitizePlainText(obj.optString("userId"), 128),
                updatedAtMs = parseIsoOrEpochTimestamp(obj.opt("updatedAtMs"))
                    .takeIf { it > 0L }
                    ?: parseIsoOrEpochTimestamp(obj.opt("updatedAt")),
                displayName = sanitizePlainText(obj.optString("displayName"), 80),
                displayNameUpdatedAtMs = obj.optLong("displayNameUpdatedAtMs", 0L),
                defaultProvider = sanitizePlainText(obj.optString("defaultProvider", CloudProviderId.GOOGLE_DRIVE.name), 32),
                defaultProviderUpdatedAtMs = obj.optLong("defaultProviderUpdatedAtMs", 0L),
                autoSaveEnabled = obj.optBoolean("autoSaveEnabled", false),
                autoSaveUpdatedAtMs = obj.optLong("autoSaveUpdatedAtMs", 0L),
                devices = devs,
                removedDevices = removedMap,
                books = booksList,
                bookmarks = bookmarksList,
                highlights = highlightsList,
                playlists = playlistsList,
                notebooks = notebooksList,
                favorites = favoritesMap,
                favoriteFontIds = favFontIds,
                favoriteFontIdsUpdatedAtMs = obj.optLong("favoriteFontIdsUpdatedAtMs", 0L),
                configUpdatedAtMs = obj.optLong("configUpdatedAtMs", 0L),
                configJson = cfgObj
            )
        }.getOrNull()
    }
}

/**
 * Strips HTML tags, control characters, and caps length so external JSON manifests/profiles
 * are always treated as untrusted data.
 */
fun sanitizePlainText(raw: String, maxLen: Int = 160): String {
    return raw
        .replace(Regex("<[^>]*>"), "")
        .replace(Regex("[\\p{Cntrl}&&[^\n\t]]"), "")
        .trim()
        .take(maxLen)
}

/**
 * Provider-agnostic cloud storage contract. The rest of Luma talks ONLY to this interface,
 * allowing Google Drive, OneDrive, and Terabox (local synced folder) to be swapped cleanly.
 */
interface StorageProvider {
    val providerId: CloudProviderId
    val isEnabledByFeatureFlag: Boolean

    fun buildSignInIntent(): Result<Intent>
    suspend fun signOut()
    suspend fun getUser(): CloudUserProfile?

    suspend fun listFolder(folderId: String, pageToken: String? = null): Result<CloudFolderPage>
    suspend fun createFolder(
        parentFolderId: String?,
        name: String,
        appProperties: Map<String, String> = emptyMap()
    ): Result<CloudFileMetadata>

    suspend fun upload(
        request: CloudUploadRequest,
        onProgress: (uploadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _, _ -> }
    ): Result<CloudFileMetadata>

    suspend fun download(
        fileId: String,
        mimeType: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _, _ -> }
    ): Result<File>

    suspend fun rename(fileId: String, newName: String): Result<Unit>
    suspend fun move(fileId: String, targetFolderId: String, previousFolderId: String): Result<Unit>
    suspend fun delete(fileId: String): Result<Unit>
    suspend fun getChanges(pageToken: String?): Result<CloudChangesPage>
    suspend fun getMetadata(fileId: String): Result<CloudFileMetadata>
}

/**
 * Active Beta provider backed by official Google Identity OAuth 2.0 + Drive API v3.
 */
class GoogleDriveStorageProvider(
    private val driveRepo: DriveRepository
) : StorageProvider {
    override val providerId: CloudProviderId = CloudProviderId.GOOGLE_DRIVE
    override val isEnabledByFeatureFlag: Boolean = CloudFeatureFlags.googleDrive

    override fun buildSignInIntent(): Result<Intent> = driveRepo.buildSignInIntent()

    override suspend fun signOut() {
        driveRepo.signOut()
    }

    override suspend fun getUser(): CloudUserProfile? {
        val snap = driveRepo.authSnapshot.value
        if (!snap.isSignedIn) return null
        val email = snap.accountEmail.ifBlank { "usuario@gmail.com" }
        val derivedName = email.substringBefore('@').replace('.', ' ').replaceFirstChar { it.uppercase() }
        return CloudUserProfile(
            userId = "google:${email.lowercase()}",
            provider = CloudProviderId.GOOGLE_DRIVE,
            email = email,
            displayName = derivedName
        )
    }

    override suspend fun listFolder(folderId: String, pageToken: String?): Result<CloudFolderPage> = runCatching {
        val page = driveRepo.apiClient.listFolderPage(folderId, pageToken)
        CloudFolderPage(
            items = page.files.map { it.toCloudMetadata(folderId) },
            nextPageToken = page.nextPageToken
        )
    }

    override suspend fun createFolder(
        parentFolderId: String?,
        name: String,
        appProperties: Map<String, String>
    ): Result<CloudFileMetadata> = Result.failure(
        UnsupportedOperationException("La creación automática de carpetas Luma/ se activa en Etapa 2.")
    )

    override suspend fun upload(
        request: CloudUploadRequest,
        onProgress: (Long, Long, Long) -> Unit
    ): Result<CloudFileMetadata> = runCatching {
        val remote = driveRepo.apiClient.uploadFileResumable(
            localFile = request.localFile,
            remoteName = request.remoteName,
            mimeType = request.mimeType,
            parentFolderId = request.parentFolderId,
            existingDriveFileId = request.existingFileId,
            onProgress = onProgress
        )
        remote.toCloudMetadata(request.parentFolderId)
    }

    override suspend fun download(
        fileId: String,
        mimeType: String,
        destinationFile: File,
        onProgress: (Long, Long, Long) -> Unit
    ): Result<File> = runCatching {
        driveRepo.apiClient.downloadFileResumable(
            driveFileId = fileId,
            mimeType = mimeType,
            destFile = destinationFile,
            expectedSizeBytes = 0L,
            isPaused = { false },
            isCancelled = { false },
            onProgress = onProgress
        )
        destinationFile
    }

    override suspend fun rename(fileId: String, newName: String): Result<Unit> = runCatching {
        driveRepo.apiClient.renameFile(fileId, newName)
    }

    override suspend fun move(fileId: String, targetFolderId: String, previousFolderId: String): Result<Unit> = runCatching {
        driveRepo.apiClient.moveFile(fileId, targetFolderId, previousFolderId)
    }

    override suspend fun delete(fileId: String): Result<Unit> = runCatching {
        driveRepo.apiClient.deleteFile(fileId)
    }

    override suspend fun getChanges(pageToken: String?): Result<CloudChangesPage> =
        Result.success(CloudChangesPage(events = emptyList(), nextPageToken = null, newStartPageToken = pageToken))

    override suspend fun getMetadata(fileId: String): Result<CloudFileMetadata> = runCatching {
        val meta = driveRepo.apiClient.getFileMetadata(fileId)
        meta.toCloudMetadata("")
    }

    private fun RemoteDriveFile.toCloudMetadata(parentId: String): CloudFileMetadata = CloudFileMetadata(
        id = id,
        name = sanitizePlainText(name, 160),
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        checksum = md5Checksum,
        modifiedTimeMs = modifiedTimeMs,
        parentId = parentId,
        thumbnailUrl = thumbnailLink,
        isFolder = mimeType == "application/vnd.google-apps.folder"
    )
}

/**
 * Functional skeleton for Microsoft OneDrive (OAuth 2.0 PKCE + Graph API + Delta query).
 * Gated behind [CloudFeatureFlags.microsoft] (disabled in Beta).
 */
class OneDriveStorageProvider : StorageProvider {
    override val providerId: CloudProviderId = CloudProviderId.ONEDRIVE
    override val isEnabledByFeatureFlag: Boolean = CloudFeatureFlags.microsoft

    private fun disabledResult(): Result<Nothing> = Result.failure(
        IllegalStateException("Microsoft OneDrive está desactivado en esta fase Beta.")
    )

    override fun buildSignInIntent(): Result<Intent> = disabledResult()
    override suspend fun signOut() = Unit
    override suspend fun getUser(): CloudUserProfile? = null
    override suspend fun listFolder(folderId: String, pageToken: String?): Result<CloudFolderPage> = disabledResult()
    override suspend fun createFolder(parentFolderId: String?, name: String, appProperties: Map<String, String>): Result<CloudFileMetadata> = disabledResult()
    override suspend fun upload(request: CloudUploadRequest, onProgress: (Long, Long, Long) -> Unit): Result<CloudFileMetadata> = disabledResult()
    override suspend fun download(fileId: String, mimeType: String, destinationFile: File, onProgress: (Long, Long, Long) -> Unit): Result<File> = disabledResult()
    override suspend fun rename(fileId: String, newName: String): Result<Unit> = disabledResult()
    override suspend fun move(fileId: String, targetFolderId: String, previousFolderId: String): Result<Unit> = disabledResult()
    override suspend fun delete(fileId: String): Result<Unit> = disabledResult()
    override suspend fun getChanges(pageToken: String?): Result<CloudChangesPage> = disabledResult()
    override suspend fun getMetadata(fileId: String): Result<CloudFileMetadata> = disabledResult()
}

/**
 * Functional skeleton for Terabox in "local synced folder" mode (zero unofficial APIs,
 * zero credential scraping — relies exclusively on the user's official Terabox app syncing a folder).
 * Gated behind [CloudFeatureFlags.terabox] (disabled in Beta).
 */
class TeraboxStorageProvider : StorageProvider {
    override val providerId: CloudProviderId = CloudProviderId.TERABOX
    override val isEnabledByFeatureFlag: Boolean = CloudFeatureFlags.terabox

    private fun disabledResult(): Result<Nothing> = Result.failure(
        IllegalStateException("Terabox (modo carpeta local sincronizada) está desactivado en esta fase Beta.")
    )

    override fun buildSignInIntent(): Result<Intent> = disabledResult()
    override suspend fun signOut() = Unit
    override suspend fun getUser(): CloudUserProfile? = null
    override suspend fun listFolder(folderId: String, pageToken: String?): Result<CloudFolderPage> = disabledResult()
    override suspend fun createFolder(parentFolderId: String?, name: String, appProperties: Map<String, String>): Result<CloudFileMetadata> = disabledResult()
    override suspend fun upload(request: CloudUploadRequest, onProgress: (Long, Long, Long) -> Unit): Result<CloudFileMetadata> = disabledResult()
    override suspend fun download(fileId: String, mimeType: String, destinationFile: File, onProgress: (Long, Long, Long) -> Unit): Result<File> = disabledResult()
    override suspend fun rename(fileId: String, newName: String): Result<Unit> = disabledResult()
    override suspend fun move(fileId: String, targetFolderId: String, previousFolderId: String): Result<Unit> = disabledResult()
    override suspend fun delete(fileId: String): Result<Unit> = disabledResult()
    override suspend fun getChanges(pageToken: String?): Result<CloudChangesPage> = disabledResult()
    override suspend fun getMetadata(fileId: String): Result<CloudFileMetadata> = disabledResult()
}
