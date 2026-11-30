package com.example.drive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local encrypted vault for user-supplied Google Drive OAuth Client ID, optional API Key,
 * and OAuth tokens. Uses Android Keystore AES-256-GCM when available on device.
 * Zero credentials are hardcoded or transmitted to any server other than Google APIs.
 */
class DriveSecureVault(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _authSnapshot = MutableStateFlow(readSnapshot())
    val authSnapshot: StateFlow<DriveAuthSnapshot> = _authSnapshot.asStateFlow()

    private val _workspaceSnapshot = MutableStateFlow(readWorkspaceSnapshot())
    val workspaceSnapshot: StateFlow<LumaDriveWorkspaceState> = _workspaceSnapshot.asStateFlow()

    private val _lastProfileSyncedAtMs = MutableStateFlow(prefs.getLong(KEY_PROFILE_LAST_SYNCED_AT, 0L))
    val lastProfileSyncedAtMs: StateFlow<Long> = _lastProfileSyncedAtMs.asStateFlow()

    private val _favoriteBooksState = MutableStateFlow(readFavoriteBooksMap())
    val favoriteBooksState: StateFlow<Map<String, Pair<Boolean, Long>>> = _favoriteBooksState.asStateFlow()

    fun getClientId(): String = readDecrypted(KEY_CLIENT_ID)
    fun getApiKey(): String = readDecrypted(KEY_API_KEY)
    fun getAccessToken(): String = readDecrypted(KEY_ACCESS_TOKEN)
    fun getRefreshToken(): String = readDecrypted(KEY_REFRESH_TOKEN)
    fun getAccountEmail(): String = readDecrypted(KEY_ACCOUNT_EMAIL)
    fun getTokenExpiresAtMs(): Long = prefs.getLong(KEY_EXPIRES_AT, 0L)
    fun getUseMinimalScope(): Boolean = prefs.getBoolean(KEY_MINIMAL_SCOPE, false)
    fun getSyncMode(): DriveSyncMode =
        DriveSyncMode.entries.firstOrNull { it.name == prefs.getString(KEY_SYNC_MODE, null) }
            ?: DriveSyncMode.WIFI_ONLY

    fun saveClientConfig(clientId: String, apiKey: String, useMinimalScope: Boolean) {
        writeEncrypted(KEY_CLIENT_ID, clientId.trim())
        writeEncrypted(KEY_API_KEY, apiKey.trim())
        prefs.edit().putBoolean(KEY_MINIMAL_SCOPE, useMinimalScope).apply()
        refreshSnapshot()
    }

    fun saveSyncMode(mode: DriveSyncMode) {
        prefs.edit().putString(KEY_SYNC_MODE, mode.name).apply()
        refreshSnapshot()
    }

    fun saveOAuthTokens(
        accessToken: String,
        refreshToken: String?,
        expiresInSec: Long,
        accountEmail: String? = null
    ) {
        val expiresAt = System.currentTimeMillis() + (expiresInSec.coerceAtLeast(60L) * 1000L)
        writeEncrypted(KEY_ACCESS_TOKEN, accessToken.trim())
        if (!refreshToken.isNullOrBlank()) {
            writeEncrypted(KEY_REFRESH_TOKEN, refreshToken.trim())
        }
        if (!accountEmail.isNullOrBlank()) {
            writeEncrypted(KEY_ACCOUNT_EMAIL, accountEmail.trim())
        }
        prefs.edit().putLong(KEY_EXPIRES_AT, expiresAt).apply()
        refreshSnapshot()
    }

    fun savePkceSession(state: String, codeVerifier: String) {
        writeEncrypted(KEY_PKCE_STATE, state)
        writeEncrypted(KEY_PKCE_VERIFIER, codeVerifier)
    }

    fun consumePkceSession(): Pair<String, String>? {
        val state = readDecrypted(KEY_PKCE_STATE)
        val verifier = readDecrypted(KEY_PKCE_VERIFIER)
        prefs.edit().remove(KEY_PKCE_STATE).remove(KEY_PKCE_VERIFIER).apply()
        if (state.isBlank() || verifier.isBlank()) return null
        return state to verifier
    }

    fun getWorkspaceSnapshot(): LumaDriveWorkspaceState = _workspaceSnapshot.value

    fun saveWorkspaceIds(
        rootFolderId: String,
        librosFolderId: String,
        cuadernosFolderId: String,
        seriesFileId: String,
        configFileId: String,
        ownerEmail: String,
        lastProvisionedAtMs: Long = System.currentTimeMillis()
    ) {
        prefs.edit()
            .putString(KEY_WS_ROOT_ID, rootFolderId.trim())
            .putString(KEY_WS_LIBROS_ID, librosFolderId.trim())
            .putString(KEY_WS_CUADERNOS_ID, cuadernosFolderId.trim())
            .putString(KEY_WS_SERIES_ID, seriesFileId.trim())
            .putString(KEY_WS_CONFIG_ID, configFileId.trim())
            .putString(KEY_WS_OWNER_EMAIL, ownerEmail.trim())
            .putLong(KEY_WS_PROVISIONED_AT, lastProvisionedAtMs)
            .apply()
        _workspaceSnapshot.value = readWorkspaceSnapshot()
    }

    fun getReadOnlyFolderIds(): Set<String> =
        prefs.getStringSet(KEY_READONLY_FOLDERS, emptySet())?.toSet() ?: emptySet()

    fun setFoldersReadOnly(folderIds: Set<String>) {
        prefs.edit().putStringSet(KEY_READONLY_FOLDERS, folderIds.toSet()).apply()
        _workspaceSnapshot.value = readWorkspaceSnapshot()
    }

    fun addReadOnlyFolderId(folderId: String) {
        val next = getReadOnlyFolderIds().toMutableSet().apply { add(folderId) }
        setFoldersReadOnly(next)
    }

    fun removeReadOnlyFolderId(folderId: String) {
        val next = getReadOnlyFolderIds().toMutableSet().apply { remove(folderId) }
        setFoldersReadOnly(next)
    }

    fun getConfigUpdatedAtMs(): Long = prefs.getLong(KEY_CONFIG_UPDATED_AT, 0L)

    fun setConfigUpdatedAtMs(ts: Long) {
        prefs.edit().putLong(KEY_CONFIG_UPDATED_AT, ts).apply()
    }

    fun getLastSyncedConfigHash(): String = prefs.getString(KEY_CONFIG_LAST_HASH, "").orEmpty()

    fun setLastSyncedConfigHash(hash: String) {
        prefs.edit().putString(KEY_CONFIG_LAST_HASH, hash).apply()
    }

    fun getLastProfileSyncedAtMs(): Long = _lastProfileSyncedAtMs.value

    fun setLastProfileSyncedAtMs(ts: Long) {
        prefs.edit().putLong(KEY_PROFILE_LAST_SYNCED_AT, ts).apply()
        _lastProfileSyncedAtMs.value = ts
    }

    fun getAppDataProfileFileId(): String = prefs.getString(KEY_PROFILE_APPDATA_FILE_ID, "").orEmpty()
    fun setAppDataProfileFileId(fileId: String) {
        prefs.edit().putString(KEY_PROFILE_APPDATA_FILE_ID, fileId.trim()).apply()
    }

    fun getWorkspaceProfileFileId(): String = prefs.getString(KEY_PROFILE_WS_FILE_ID, "").orEmpty()
    fun setWorkspaceProfileFileId(fileId: String) {
        prefs.edit().putString(KEY_PROFILE_WS_FILE_ID, fileId.trim()).apply()
    }

    fun getFavoriteFontIdsUpdatedAtMs(): Long = prefs.getLong(KEY_FAVORITE_FONTS_UPDATED_AT, 0L)
    fun setFavoriteFontIdsUpdatedAtMs(ts: Long) {
        prefs.edit().putLong(KEY_FAVORITE_FONTS_UPDATED_AT, ts).apply()
    }

    fun getRemovedDevices(): Map<String, Long> = readLongMap(KEY_REMOVED_DEVICES_JSON)

    fun recordRemovedDevice(deviceId: String, timestampMs: Long = System.currentTimeMillis()) {
        if (deviceId.isBlank()) return
        val next = readLongMap(KEY_REMOVED_DEVICES_JSON).toMutableMap()
        next[deviceId] = timestampMs
        val trimmed = next.entries.sortedByDescending { it.value }.take(40).associate { it.key to it.value }
        writeLongMap(KEY_REMOVED_DEVICES_JSON, trimmed)
    }

    fun replaceRemovedDevices(map: Map<String, Long>) {
        val trimmed = map.entries.sortedByDescending { it.value }.take(40).associate { it.key to it.value }
        writeLongMap(KEY_REMOVED_DEVICES_JSON, trimmed)
    }

    fun getBookUpdatedAtMap(): Map<String, Long> = readLongMap(KEY_BOOK_UPDATED_AT_JSON)
    fun touchBookUpdatedAt(syncKey: String, timestampMs: Long = System.currentTimeMillis()) {
        if (syncKey.isBlank()) return
        val next = readLongMap(KEY_BOOK_UPDATED_AT_JSON).toMutableMap()
        next[syncKey] = maxOf(next[syncKey] ?: 0L, timestampMs)
        writeLongMap(KEY_BOOK_UPDATED_AT_JSON, next)
    }

    fun replaceBookUpdatedAtMap(map: Map<String, Long>) {
        writeLongMap(KEY_BOOK_UPDATED_AT_JSON, map)
    }

    fun getDeletedBooks(): Map<String, Long> = readLongMap(KEY_DELETED_BOOKS_JSON)
    fun recordDeletedBook(syncKey: String, timestampMs: Long = System.currentTimeMillis()) {
        if (syncKey.isBlank()) return
        val next = readLongMap(KEY_DELETED_BOOKS_JSON).toMutableMap()
        next[syncKey] = timestampMs
        writeLongMap(KEY_DELETED_BOOKS_JSON, next)
    }
    fun replaceDeletedBooks(map: Map<String, Long>) {
        writeLongMap(KEY_DELETED_BOOKS_JSON, map)
    }

    fun getDeletedBookmarks(): Map<String, Long> = readLongMap(KEY_DELETED_BOOKMARKS_JSON)
    fun recordDeletedBookmark(key: String, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val next = readLongMap(KEY_DELETED_BOOKMARKS_JSON).toMutableMap()
        next[key] = timestampMs
        writeLongMap(KEY_DELETED_BOOKMARKS_JSON, next)
    }
    fun replaceDeletedBookmarks(map: Map<String, Long>) {
        writeLongMap(KEY_DELETED_BOOKMARKS_JSON, map)
    }

    fun getHighlightUpdatedAtMap(): Map<String, Long> = readLongMap(KEY_HIGHLIGHT_UPDATED_AT_JSON)
    fun touchHighlightUpdatedAt(key: String, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val next = readLongMap(KEY_HIGHLIGHT_UPDATED_AT_JSON).toMutableMap()
        next[key] = maxOf(next[key] ?: 0L, timestampMs)
        writeLongMap(KEY_HIGHLIGHT_UPDATED_AT_JSON, next)
    }
    fun replaceHighlightUpdatedAtMap(map: Map<String, Long>) {
        writeLongMap(KEY_HIGHLIGHT_UPDATED_AT_JSON, map)
    }

    fun getDeletedHighlights(): Map<String, Long> = readLongMap(KEY_DELETED_HIGHLIGHTS_JSON)
    fun recordDeletedHighlight(key: String, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val next = readLongMap(KEY_DELETED_HIGHLIGHTS_JSON).toMutableMap()
        next[key] = timestampMs
        writeLongMap(KEY_DELETED_HIGHLIGHTS_JSON, next)
    }
    fun replaceDeletedHighlights(map: Map<String, Long>) {
        writeLongMap(KEY_DELETED_HIGHLIGHTS_JSON, map)
    }

    fun getPlaylistUpdatedAtMap(): Map<String, Long> = readLongMap(KEY_PLAYLIST_UPDATED_AT_JSON)
    fun touchPlaylistUpdatedAt(key: String, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val next = readLongMap(KEY_PLAYLIST_UPDATED_AT_JSON).toMutableMap()
        next[key] = maxOf(next[key] ?: 0L, timestampMs)
        writeLongMap(KEY_PLAYLIST_UPDATED_AT_JSON, next)
    }
    fun replacePlaylistUpdatedAtMap(map: Map<String, Long>) {
        writeLongMap(KEY_PLAYLIST_UPDATED_AT_JSON, map)
    }

    fun getDeletedPlaylists(): Map<String, Long> = readLongMap(KEY_DELETED_PLAYLISTS_JSON)
    fun recordDeletedPlaylist(key: String, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val next = readLongMap(KEY_DELETED_PLAYLISTS_JSON).toMutableMap()
        next[key] = timestampMs
        writeLongMap(KEY_DELETED_PLAYLISTS_JSON, next)
    }
    fun replaceDeletedPlaylists(map: Map<String, Long>) {
        writeLongMap(KEY_DELETED_PLAYLISTS_JSON, map)
    }

    fun getDeletedNotebooks(): Map<String, Long> = readLongMap(KEY_DELETED_NOTEBOOKS_JSON)
    fun recordDeletedNotebook(syncKey: String, timestampMs: Long = System.currentTimeMillis()) {
        if (syncKey.isBlank()) return
        val next = readLongMap(KEY_DELETED_NOTEBOOKS_JSON).toMutableMap()
        next[syncKey] = timestampMs
        writeLongMap(KEY_DELETED_NOTEBOOKS_JSON, next)
    }
    fun replaceDeletedNotebooks(map: Map<String, Long>) {
        writeLongMap(KEY_DELETED_NOTEBOOKS_JSON, map)
    }

    fun getFavoriteBooksMap(): Map<String, Pair<Boolean, Long>> = _favoriteBooksState.value

    fun setBookFavorite(syncKey: String, isFavorite: Boolean, updatedAtMs: Long = System.currentTimeMillis()) {
        if (syncKey.isBlank()) return
        val next = readFavoriteBooksMap().toMutableMap()
        next[syncKey] = isFavorite to updatedAtMs
        writeFavoriteBooksMap(next)
    }

    fun replaceFavoriteBooksMap(map: Map<String, Pair<Boolean, Long>>) {
        writeFavoriteBooksMap(map)
    }

    private fun readLongMap(prefKey: String): Map<String, Long> {
        val raw = prefs.getString(prefKey, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, obj.optLong(k, 0L))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun writeLongMap(prefKey: String, map: Map<String, Long>) {
        val obj = JSONObject()
        map.entries.take(500).forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(prefKey, obj.toString()).apply()
    }

    private fun readFavoriteBooksMap(): Map<String, Pair<Boolean, Long>> {
        val raw = prefs.getString(KEY_FAVORITE_BOOKS_JSON, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val entry = obj.optJSONObject(k) ?: continue
                    put(k, entry.optBoolean("f", false) to entry.optLong("t", 0L))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun writeFavoriteBooksMap(map: Map<String, Pair<Boolean, Long>>) {
        val obj = JSONObject()
        map.forEach { (k, pair) ->
            obj.put(k, JSONObject().put("f", pair.first).put("t", pair.second))
        }
        prefs.edit().putString(KEY_FAVORITE_BOOKS_JSON, obj.toString()).apply()
        _favoriteBooksState.value = map
    }

    fun clearAuthTokens() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_PKCE_STATE)
            .remove(KEY_PKCE_VERIFIER)
            .apply()
        refreshSnapshot()
    }

    fun clearWorkspaceMetadata() {
        prefs.edit()
            .remove(KEY_WS_ROOT_ID)
            .remove(KEY_WS_LIBROS_ID)
            .remove(KEY_WS_CUADERNOS_ID)
            .remove(KEY_WS_SERIES_ID)
            .remove(KEY_WS_CONFIG_ID)
            .remove(KEY_WS_OWNER_EMAIL)
            .remove(KEY_WS_PROVISIONED_AT)
            .remove(KEY_CONFIG_UPDATED_AT)
            .remove(KEY_CONFIG_LAST_HASH)
            .remove(KEY_PROFILE_LAST_SYNCED_AT)
            .remove(KEY_PROFILE_APPDATA_FILE_ID)
            .remove(KEY_PROFILE_WS_FILE_ID)
            .remove(KEY_FAVORITE_FONTS_UPDATED_AT)
            .remove(KEY_REMOVED_DEVICES_JSON)
            .apply()
        _lastProfileSyncedAtMs.value = 0L
        _workspaceSnapshot.value = readWorkspaceSnapshot()
    }

    private fun refreshSnapshot() {
        _authSnapshot.value = readSnapshot()
    }

    private fun readSnapshot(): DriveAuthSnapshot {
        val token = getAccessToken()
        val refresh = getRefreshToken()
        return DriveAuthSnapshot(
            clientId = getClientId(),
            apiKey = getApiKey(),
            accountEmail = getAccountEmail(),
            isSignedIn = token.isNotBlank() || refresh.isNotBlank(),
            tokenExpiresAtMs = getTokenExpiresAtMs(),
            hasRefreshToken = refresh.isNotBlank(),
            useMinimalDriveFileScope = getUseMinimalScope(),
            syncMode = getSyncMode()
        )
    }

    private fun readWorkspaceSnapshot(): LumaDriveWorkspaceState = LumaDriveWorkspaceState(
        rootFolderId = prefs.getString(KEY_WS_ROOT_ID, "").orEmpty(),
        librosFolderId = prefs.getString(KEY_WS_LIBROS_ID, "").orEmpty(),
        cuadernosFolderId = prefs.getString(KEY_WS_CUADERNOS_ID, "").orEmpty(),
        seriesFileId = prefs.getString(KEY_WS_SERIES_ID, "").orEmpty(),
        configFileId = prefs.getString(KEY_WS_CONFIG_ID, "").orEmpty(),
        ownerEmail = prefs.getString(KEY_WS_OWNER_EMAIL, "").orEmpty(),
        lastProvisionedAtMs = prefs.getLong(KEY_WS_PROVISIONED_AT, 0L),
        readOnlyFolderIds = getReadOnlyFolderIds()
    )

    private fun writeEncrypted(key: String, plain: String) {
        if (plain.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val encoded = encryptValue(plain)
        prefs.edit().putString(key, encoded).apply()
    }

    private fun readDecrypted(key: String): String {
        val stored = prefs.getString(key, null) ?: return ""
        return decryptValue(stored)
    }

    private fun getOrCreateKeystoreSecret(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            generator.generateKey()
        }.getOrNull()
    }

    private fun encryptValue(plain: String): String {
        val secretKey = getOrCreateKeystoreSecret()
        if (secretKey != null) {
            val encrypted = runCatching {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                val iv = cipher.iv
                val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
                val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
                "$PREFIX_GCM$ivB64:$dataB64"
            }.getOrNull()
            if (encrypted != null) return encrypted
        }
        // Fallback for JVM/Robolectric test environments without AndroidKeyStore
        val rawB64 = Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "$PREFIX_PLAIN$rawB64"
    }

    private fun decryptValue(stored: String): String {
        return when {
            stored.startsWith(PREFIX_GCM) -> {
                val payload = stored.removePrefix(PREFIX_GCM)
                val parts = payload.split(":", limit = 2)
                if (parts.size != 2) return ""
                val secretKey = getOrCreateKeystoreSecret() ?: return ""
                runCatching {
                    val iv = Base64.decode(parts[0], Base64.NO_WRAP)
                    val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                    String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
                }.getOrDefault("")
            }
            stored.startsWith(PREFIX_PLAIN) -> {
                runCatching {
                    String(Base64.decode(stored.removePrefix(PREFIX_PLAIN), Base64.NO_WRAP), Charsets.UTF_8)
                }.getOrDefault("")
            }
            else -> ""
        }
    }

    companion object {
        private const val PREFS_NAME = "luma_drive_secure_vault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "luma_drive_aes_gcm_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX_GCM = "gcm1:"
        private const val PREFIX_PLAIN = "b64:"

        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_EXPIRES_AT = "expires_at"
        private const val KEY_MINIMAL_SCOPE = "minimal_scope"
        private const val KEY_SYNC_MODE = "sync_mode"
        private const val KEY_PKCE_STATE = "pkce_state"
        private const val KEY_PKCE_VERIFIER = "pkce_verifier"
        private const val KEY_WS_ROOT_ID = "ws_root_id"
        private const val KEY_WS_LIBROS_ID = "ws_libros_id"
        private const val KEY_WS_CUADERNOS_ID = "ws_cuadernos_id"
        private const val KEY_WS_SERIES_ID = "ws_series_id"
        private const val KEY_WS_CONFIG_ID = "ws_config_id"
        private const val KEY_WS_OWNER_EMAIL = "ws_owner_email"
        private const val KEY_WS_PROVISIONED_AT = "ws_provisioned_at"
        private const val KEY_READONLY_FOLDERS = "ws_readonly_folders"
        private const val KEY_CONFIG_UPDATED_AT = "ws_config_updated_at"
        private const val KEY_CONFIG_LAST_HASH = "ws_config_last_hash"
        private const val KEY_PROFILE_LAST_SYNCED_AT = "profile_last_synced_at"
        private const val KEY_PROFILE_APPDATA_FILE_ID = "profile_appdata_file_id"
        private const val KEY_PROFILE_WS_FILE_ID = "profile_ws_file_id"
        private const val KEY_FAVORITE_FONTS_UPDATED_AT = "favorite_fonts_updated_at"
        private const val KEY_REMOVED_DEVICES_JSON = "removed_devices_json"
        private const val KEY_BOOK_UPDATED_AT_JSON = "book_updated_at_json"
        private const val KEY_DELETED_BOOKS_JSON = "deleted_books_json"
        private const val KEY_DELETED_BOOKMARKS_JSON = "deleted_bookmarks_json"
        private const val KEY_HIGHLIGHT_UPDATED_AT_JSON = "highlight_updated_at_json"
        private const val KEY_DELETED_HIGHLIGHTS_JSON = "deleted_highlights_json"
        private const val KEY_PLAYLIST_UPDATED_AT_JSON = "playlist_updated_at_json"
        private const val KEY_DELETED_PLAYLISTS_JSON = "deleted_playlists_json"
        private const val KEY_DELETED_NOTEBOOKS_JSON = "deleted_notebooks_json"
        private const val KEY_FAVORITE_BOOKS_JSON = "favorite_books_json"
    }
}
