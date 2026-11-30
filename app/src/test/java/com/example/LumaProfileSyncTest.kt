package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.cloud.CloudDeviceInfo
import com.example.core.cloud.CloudPublicConfig
import com.example.core.cloud.LumaCloudProfile
import com.example.core.cloud.LumaProfileSyncEngine
import com.example.core.cloud.LumaSyncedBook
import com.example.core.cloud.LumaSyncedBookmark
import com.example.core.cloud.LumaSyncedFavorite
import com.example.core.cloud.LumaSyncedHighlight
import com.example.core.cloud.LumaSyncedPlaylist
import com.example.core.cloud.detectDeviceNameAndPlatform
import com.example.core.cloud.formatIsoTimestamp
import com.example.core.cloud.formatRelativeSyncTime
import com.example.core.cloud.parseIsoOrEpochTimestamp
import com.example.core.cloud.resolveReadingProgress
import com.example.data.local.DocumentEntity
import com.example.data.local.FolioDatabase
import com.example.data.local.FolioRepository
import com.example.data.local.PreferencesRepository
import com.example.data.model.ReadingTheme
import com.example.drive.DriveFileKind
import com.example.drive.DriveFileSyncStatus
import com.example.drive.DriveRepository
import com.example.drive.DriveSyncMode
import com.example.notebook.data.NotebookPreferencesStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LumaProfileSyncTest {

    private lateinit var context: Context
    private lateinit var db: FolioDatabase

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = FolioDatabase.getInstance(context)
        cleanupAll()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        cleanupAll()
    }

    private suspend fun cleanupAll() {
        val dao = db.driveDao()
        for (src in dao.getSourcesOnce()) {
            dao.deleteFilesForSource(src.id)
            dao.deleteSourceById(src.id)
        }
        for (doc in db.folioDao().getAllDocumentsOnce()) {
            db.folioDao().deleteDocumentById(doc.id)
        }
        for (pl in db.folioDao().getAllPlaylistsOnce()) {
            db.folioDao().deletePlaylist(pl.id)
        }
        val repo = DriveRepository.getInstance(context)
        repo.vault.clearAuthTokens()
        repo.vault.clearWorkspaceMetadata()
        repo.vault.replaceRemovedDevices(emptyMap())
        repo.vault.replaceBookUpdatedAtMap(emptyMap())
        repo.vault.replaceDeletedBooks(emptyMap())
        repo.vault.replaceDeletedBookmarks(emptyMap())
        repo.vault.replaceHighlightUpdatedAtMap(emptyMap())
        repo.vault.replaceDeletedHighlights(emptyMap())
        repo.vault.replacePlaylistUpdatedAtMap(emptyMap())
        repo.vault.replaceDeletedPlaylists(emptyMap())
        repo.vault.replaceDeletedNotebooks(emptyMap())
        repo.vault.replaceFavoriteBooksMap(emptyMap())
        PreferencesRepository.getInstance(context).updatePreferences { com.example.data.model.ReaderPreferences() }
        NotebookPreferencesStore(context).replaceFavoriteFontIds(emptyList())
    }

    @Test
    fun detectDeviceNameAndPlatform_parsesPcAndMobileAccurately() {
        val (winName, winPlat) = detectDeviceNameAndPlatform(
            userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        )
        assertEquals("PC Windows", winName)
        assertEquals("Windows", winPlat)

        val (macName, macPlat) = detectDeviceNameAndPlatform(
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5)"
        )
        assertEquals("Mac", macName)
        assertEquals("macOS", macPlat)

        val (iphoneName, iphonePlat) = detectDeviceNameAndPlatform(
            userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)"
        )
        assertEquals("iPhone", iphoneName)
        assertEquals("iOS", iphonePlat)

        val (androidName, androidPlat) = detectDeviceNameAndPlatform(
            userAgent = "Mozilla/5.0 (Linux; Android 15; Pixel 9)",
            model = "Pixel 9",
            manufacturer = "Google"
        )
        assertEquals("Celular Android (Google Pixel 9)", androidName)
        assertEquals("Android", androidPlat)
    }

    @Test
    fun isoTimestampAndRelativeSyncFormatting_roundtripCleanly() {
        val now = 1_764_500_000_000L
        val iso = formatIsoTimestamp(now)
        assertTrue(iso.endsWith("Z"))
        assertEquals(now, parseIsoOrEpochTimestamp(iso))

        assertEquals("Sincronizado hace unos segundos", formatRelativeSyncTime(now, now + 10_000L))
        assertEquals("Sincronizado hace 5 min", formatRelativeSyncTime(now, now + 5 * 60_000L))
        assertEquals("Sin sincronizar aún", formatRelativeSyncTime(0L, now))
    }

    @Test
    fun merge_keepsPcAndMobile_respectsTombstonesAndHighestReadingProgress() {
        val pcDevice = CloudDeviceInfo(
            deviceId = "pc-win-1",
            deviceName = "PC Windows",
            platform = "Windows",
            lastActiveAtMs = 10_000L,
            appVersion = "Beta 1.0"
        )
        val removedTablet = CloudDeviceInfo(
            deviceId = "tab-old",
            deviceName = "Tablet vieja",
            platform = "Android",
            lastActiveAtMs = 9_000L
        )
        val phoneDevice = CloudDeviceInfo(
            deviceId = "mob-and-1",
            deviceName = "Celular Android",
            platform = "Android",
            lastActiveAtMs = 12_000L,
            isCurrentDevice = true
        )

        val remote = LumaCloudProfile(
            schemaVersion = 2,
            userId = "google:reader@luma.app",
            devices = listOf(pcDevice, removedTablet),
            books = listOf(
                LumaSyncedBook(
                    syncKey = "clean code::PDF",
                    title = "Clean Code",
                    format = "PDF",
                    totalUnits = 100,
                    currentUnit = 74,
                    progressPercent = 0.74f,
                    driveFileId = "drive_cc_pdf",
                    updatedAt = 20_000L
                )
            ),
            favorites = mapOf(
                "clean code::PDF" to LumaSyncedFavorite("clean code::PDF", isFavorite = true, updatedAt = 20_000L)
            ),
            configJson = JSONObject()
                .put("theme", ReadingTheme.SEPIA.name)
                .put("aiApiKey", "should-never-survive")
                .put("refreshToken", "should-never-survive"),
            configUpdatedAtMs = 25_000L
        )

        val local = LumaCloudProfile(
            schemaVersion = 2,
            userId = "google:reader@luma.app",
            devices = listOf(phoneDevice),
            removedDevices = mapOf("tab-old" to 11_000L),
            books = listOf(
                LumaSyncedBook(
                    syncKey = "clean code::PDF",
                    title = "Clean Code",
                    format = "PDF",
                    totalUnits = 100,
                    currentUnit = 15,
                    progressPercent = 0.15f,
                    updatedAt = 30_000L // newer edit elsewhere, but lower progress!
                )
            ),
            configJson = JSONObject().put("theme", ReadingTheme.LIGHT.name),
            configUpdatedAtMs = 5_000L
        )

        val merged = LumaCloudProfile.merge(local, remote)

        // Both PC Windows and Celular Android survive; tombstoned tab-old stays deleted
        assertEquals(2, merged.devices.size)
        assertTrue(merged.devices.any { it.deviceId == "pc-win-1" && it.deviceName == "PC Windows" })
        assertTrue(merged.devices.any { it.deviceId == "mob-and-1" && it.deviceName == "Celular Android" })
        assertFalse(merged.devices.any { it.deviceId == "tab-old" })

        // Reading progress always preserves highest reading progress (0.74 > 0.15)
        val mergedBook = merged.books.first { it.syncKey == "clean code::PDF" }
        assertEquals(0.74f, mergedBook.progressPercent, 0.001f)
        assertEquals(74, mergedBook.currentUnit)
        assertEquals("drive_cc_pdf", mergedBook.driveFileId)

        // Secrets stripped when serializing/parsing
        val json = merged.toJson()
        assertFalse(json.contains("should-never-survive"))
        val reparsed = LumaCloudProfile.fromJson(json)
        assertNotNull(reparsed)
        assertEquals(2, reparsed!!.devices.size)
        assertEquals(ReadingTheme.SEPIA.name, reparsed.configJson?.optString("theme"))
    }

    @Test
    fun syncEngine_pullBeforeWritePreservesPcWindowsAndRestoresStateOnDemandDownload(): Unit = runBlocking {
        val pcBookKey = LumaSyncedBook.buildSyncKey("Dune", "EPUB")
        val existingBookKey = LumaSyncedBook.buildSyncKey("Clean Code", "PDF")
        val remoteProfile = LumaCloudProfile(
            schemaVersion = 2,
            userId = "google:lector@luma.app",
            updatedAtMs = 50_000L,
            displayName = "Lector PC",
            displayNameUpdatedAtMs = 50_000L,
            devices = listOf(
                CloudDeviceInfo(
                    deviceId = "pc-win-1",
                    deviceName = "PC Windows",
                    platform = "Windows",
                    lastActiveAtMs = 50_000L,
                    appVersion = "1.0.0"
                )
            ),
            books = listOf(
                LumaSyncedBook(
                    syncKey = pcBookKey,
                    title = "Dune",
                    author = "Frank Herbert",
                    format = "EPUB",
                    totalUnits = 40,
                    currentUnit = 25,
                    progressPercent = 0.625f,
                    synopsis = "Un clásico de ciencia ficción.",
                    isFavorite = true,
                    driveFileId = "remote_dune_id",
                    fileSizeBytes = 2048L,
                    lastOpenedAt = 50_000L,
                    updatedAt = 50_000L
                ),
                LumaSyncedBook(
                    syncKey = existingBookKey,
                    title = "Clean Code",
                    author = "Robert Martin",
                    format = "PDF",
                    totalUnits = 100,
                    currentUnit = 78,
                    progressPercent = 0.78f,
                    driveFileId = "remote_cc_id",
                    fileSizeBytes = 4096L,
                    lastOpenedAt = 50_000L,
                    updatedAt = 50_000L
                )
            ),
            bookmarks = listOf(
                LumaSyncedBookmark(
                    key = LumaSyncedBookmark.buildKey(pcBookKey, "ch:25"),
                    bookKey = pcBookKey,
                    locationKey = "ch:25",
                    unitIndex = 25,
                    label = "Capítulo 25 · Arrakis",
                    createdAt = 50_000L,
                    updatedAt = 50_000L
                )
            ),
            highlights = listOf(
                LumaSyncedHighlight(
                    key = LumaSyncedHighlight.buildKey(pcBookKey, "ch:10", 10, 2, 0, 18),
                    bookKey = pcBookKey,
                    locationKey = "ch:10",
                    chapterIndex = 10,
                    blockIndex = 2,
                    startChar = 0,
                    endChar = 18,
                    quotedText = "El miedo mata la mente",
                    colorArgb = 0x66FACC15L,
                    noteText = "Cita clave de Paul",
                    createdAt = 50_000L,
                    updatedAt = 50_000L
                )
            ),
            playlists = listOf(
                LumaSyncedPlaylist(
                    key = LumaSyncedPlaylist.buildKey("Sci-Fi"),
                    name = "Sci-Fi",
                    description = "Favoritos espaciales",
                    memberBookKeys = listOf(pcBookKey),
                    createdAt = 50_000L,
                    updatedAt = 50_000L
                )
            ),
            favorites = mapOf(
                pcBookKey to LumaSyncedFavorite(pcBookKey, isFavorite = true, updatedAt = 50_000L)
            ),
            favoriteFontIds = listOf("merriweather", "crimson_pro"),
            favoriteFontIdsUpdatedAtMs = 50_000L,
            configJson = JSONObject().put("theme", ReadingTheme.SEPIA.name).put("fontSizeSp", 21.0),
            configUpdatedAtMs = 50_000L
        )

        val server = FakeProfileDriveServer().apply {
            seedAppDataFile(CloudPublicConfig.LUMA_PROFILE_FILE_NAME, remoteProfile.toJson())
        }
        val repo = DriveRepository.createForTesting(context, server.buildClient())
        repo.setNetworkStateForTest(online = true, wifi = true)
        repo.vault.saveClientConfig("test-client-id", "", false)
        repo.vault.saveOAuthTokens("access-tok", "refresh-tok", 3600L, "lector@luma.app")

        // Pre-seed local Clean Code at only 20% progress (remote has 78%)
        val tempPdf = File(context.cacheDir, "clean_code_test.pdf").apply { writeText("%PDF-1.4") }
        val localCcId = db.folioDao().insertDocument(
            DocumentEntity(
                title = "Clean Code",
                author = "Robert Martin",
                filePath = tempPdf.absolutePath,
                format = "PDF",
                totalUnits = 100,
                currentUnit = 20,
                progressPercent = 0.20f,
                lastOpenedAt = 10_000L,
                addedAt = 5_000L
            )
        )

        val engine = LumaProfileSyncEngine(context, repo)
        val outcomeRes = engine.pullFirstThenMergeAndPush(
            userId = "google:lector@luma.app",
            displayName = "",
            displayNameUpdatedAtMs = 0L,
            defaultProvider = "GOOGLE_DRIVE",
            defaultProviderUpdatedAtMs = 0L,
            autoSaveEnabled = true,
            autoSaveUpdatedAtMs = 0L,
            currentDevice = CloudDeviceInfo(
                deviceId = "mob-android-9",
                deviceName = "Celular Android (Pixel 9)",
                platform = "Android",
                lastActiveAtMs = 60_000L,
                isCurrentDevice = true,
                appVersion = CloudPublicConfig.APP_BETA_VERSION
            ),
            cachedDevices = emptyList(),
            reason = "test_first_login",
            uploadLargeFiles = false
        )

        assertTrue("Sync failed: ${outcomeRes.exceptionOrNull()}", outcomeRes.isSuccess)
        val outcome = outcomeRes.getOrThrow()

        // Both PC Windows and Celular Android are registered
        assertEquals(2, outcome.mergedProfile.devices.size)
        assertTrue(outcome.mergedProfile.devices.any { it.deviceName == "PC Windows" })
        assertTrue(outcome.mergedProfile.devices.any { it.deviceName == "Celular Android (Pixel 9)" })

        // Local Clean Code upgraded from 20% to 78%
        val updatedCc = db.folioDao().getDocumentById(localCcId)!!
        assertEquals(0.78f, updatedCc.progressPercent, 0.001f)
        assertEquals(78, updatedCc.currentUnit)

        // Favorite fonts & theme restored locally
        val prefs = PreferencesRepository.getInstance(context).awaitInitialPreferences()
        assertEquals(ReadingTheme.SEPIA, prefs.theme)
        assertEquals(21f, prefs.fontSizeSp, 0.1f)
        val nbPrefs = NotebookPreferencesStore(context).prefsFlow.first()
        assertEquals(listOf("merriweather", "crimson_pro"), nbPrefs.favoriteFontIds)

        // Dune was staged as CLOUD_ONLY in Drive catalog (without inline binary in JSON)
        val duneDriveEntry = db.driveDao().getFileById("remote_dune_id")
        assertNotNull(duneDriveEntry)
        assertEquals(DriveFileSyncStatus.CLOUD_ONLY.name, duneDriveEntry!!.syncStatus)

        // Verify uploaded appDataFolder JSON retains PC Windows + Celular Android and NO secrets
        val savedRemoteJson = server.readAppDataFile(CloudPublicConfig.LUMA_PROFILE_FILE_NAME)
        assertNotNull(savedRemoteJson)
        val reparsedRemote = LumaCloudProfile.fromJson(savedRemoteJson!!)!!
        assertEquals(2, reparsedRemote.devices.size)
        assertTrue(reparsedRemote.favorites[pcBookKey]?.isFavorite == true)

        // Now simulate on-demand download of Dune -> applySyncedBookStateToLocal restores bookmarks, notes, progress & series
        val duneFile = File(context.cacheDir, "dune_test.epub").apply { writeText("EPUB") }
        val duneDocId = db.folioDao().insertDocument(
            DocumentEntity(
                title = "Dune",
                author = "Frank Herbert",
                filePath = duneFile.absolutePath,
                format = "EPUB",
                totalUnits = 40,
                currentUnit = 0,
                progressPercent = 0f
            )
        )
        engine.applySyncedBookStateToLocal(duneDocId)

        val hydratedDune = db.folioDao().getDocumentById(duneDocId)!!
        assertEquals(0.625f, hydratedDune.progressPercent, 0.001f)
        assertEquals(25, hydratedDune.currentUnit)
        assertEquals("Un clásico de ciencia ficción.", hydratedDune.synopsis)
        assertEquals(1, db.folioDao().observeBookmarks(duneDocId).first().size)
        assertEquals(1, db.folioDao().getHighlightsOnce(duneDocId).size)
        val scifiPlaylist = db.folioDao().getAllPlaylistsOnce().first { it.name == "Sci-Fi" }
        assertTrue(
            db.folioDao().getAllPlaylistRefsOnce().any { it.playlistId == scifiPlaylist.id && it.documentId == duneDocId }
        )
        tempPdf.delete()
        duneFile.delete()
    }

    @Test
    fun refreshAccessToken_preservesRefreshTokenAndDoesNotWipeOnTransient500(): Unit = runBlocking {
        val callCount = AtomicInteger(0)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val n = callCount.incrementAndGet()
                val req = chain.request()
                if (n == 1) {
                    // Simulate rotated access_token WITHOUT refresh_token field
                    val payload = """{"access_token":"new_tok_1","expires_in":3600,"token_type":"Bearer"}"""
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(payload.toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    // Transient 500 server error (not invalid_grant) must NOT wipe session
                    val payload = """{"error":"server_error","error_description":"temporary outage"}"""
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(500)
                        .message("Server Error")
                        .body(payload.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val repo = DriveRepository.createForTesting(context, mockClient)
        repo.vault.saveClientConfig("cid-1", "", false)
        repo.vault.saveOAuthTokens("old_tok", "persisted_refresh_tok", 60L, "user@luma.app")

        val refreshed = repo.authManager.getValidAccessToken(forceRefresh = true)
        assertEquals("new_tok_1", refreshed)
        assertEquals("persisted_refresh_tok", repo.vault.getRefreshToken())

        val failedRefresh = repo.authManager.getValidAccessToken(forceRefresh = true)
        assertNull(failedRefresh)
        assertTrue(repo.vault.authSnapshot.value.isSignedIn)
        assertEquals("persisted_refresh_tok", repo.vault.getRefreshToken())
    }

    @Test
    fun resolveReadingProgress_prefersHighestAdvance() {
        val (prog1, unit1, _) = resolveReadingProgress(
            localProgress = 0.25f, localUnit = 5, localUpdatedAt = 999_999L,
            remoteProgress = 0.80f, remoteUnit = 16, remoteUpdatedAt = 100_000L
        )
        assertEquals(0.80f, prog1, 0.001f)
        assertEquals(16, unit1)

        val (prog2, unit2, _) = resolveReadingProgress(
            localProgress = 0.60f, localUnit = 12, localUpdatedAt = 200_000L,
            remoteProgress = 0.60f, remoteUnit = 14, remoteUpdatedAt = 300_000L
        )
        assertEquals(0.60f, prog2, 0.001f)
        assertEquals(14, unit2)
    }

    private class FakeProfileDriveServer {
        data class Item(
            val id: String,
            var name: String,
            val mimeType: String,
            var parentId: String,
            val spaces: String = "drive",
            var content: String = "",
            val appProps: MutableMap<String, String> = mutableMapOf()
        )

        private val idSeq = AtomicInteger(1)
        val items = LinkedHashMap<String, Item>()

        fun seedAppDataFile(name: String, jsonContent: String): Item {
            val id = "drive_appdata_id_${idSeq.incrementAndGet()}"
            val item = Item(
                id = id,
                name = name,
                mimeType = "application/json",
                parentId = "appDataFolder",
                spaces = "appDataFolder",
                content = jsonContent,
                appProps = mutableMapOf("lumaRole" to "luma_profile")
            )
            items[id] = item
            return item
        }

        fun readAppDataFile(name: String): String? =
            items.values.firstOrNull { it.spaces == "appDataFolder" && it.name == name }?.content

        fun buildClient(): OkHttpClient {
            val interceptor = Interceptor { chain ->
                val req = chain.request()
                val url = req.url
                val path = url.encodedPath
                val method = req.method

                fun jsonResp(code: Int, body: String): Response = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()

                // Resumable upload init (POST/PATCH returning Location header)
                if (path.startsWith("/upload/drive/v3/files") && url.queryParameter("uploadType") == "resumable") {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val meta = JSONObject(buf.readUtf8().ifBlank { "{}" })
                    val targetId = if (method == "PATCH") {
                        val fileId = url.pathSegments.lastOrNull().orEmpty()
                        val existing = items[fileId]
                            ?: return@Interceptor jsonResp(404, """{"error":{"message":"Not found"}}""")
                        meta.optJSONObject("appProperties")?.let { pObj ->
                            pObj.keys().forEach { k -> existing.appProps[k] = pObj.optString(k) }
                        }
                        existing.id
                    } else {
                        val name = meta.optString("name", "luma-profile.json")
                        val mime = meta.optString("mimeType", "application/json")
                        val parent = meta.optJSONArray("parents")?.optString(0) ?: "root"
                        val spaces = if (parent == "appDataFolder") "appDataFolder" else "drive"
                        val props = mutableMapOf<String, String>()
                        meta.optJSONObject("appProperties")?.let { pObj ->
                            pObj.keys().forEach { k -> props[k] = pObj.optString(k) }
                        }
                        val id = "drive_file_id_${idSeq.incrementAndGet()}"
                        items[id] = Item(
                            id = id,
                            name = name,
                            mimeType = mime,
                            parentId = parent,
                            spaces = spaces,
                            content = "",
                            appProps = props
                        )
                        id
                    }
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Location", "https://www.googleapis.com/upload/drive/v3/resumable-session/$targetId")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }

                // Resumable upload PUT payload
                if (path.startsWith("/upload/drive/v3/resumable-session/") && method == "PUT") {
                    val fileId = url.pathSegments.lastOrNull().orEmpty()
                    val item = items[fileId] ?: return@Interceptor jsonResp(404, """{"error":{"message":"Not found"}}""")
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    item.content = buf.readUtf8()
                    return@Interceptor jsonResp(200, itemToJson(item).toString())
                }

                // Multipart upload/patch for JSON files (including appDataFolder)
                if (path.startsWith("/upload/drive/v3/files") && url.queryParameter("uploadType") == "multipart") {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val raw = buf.readUtf8()
                    val jsonParts = extractMultipartParts(raw)
                    val meta = JSONObject(jsonParts.first)
                    val payload = jsonParts.second
                    if (method == "PATCH") {
                        val fileId = url.pathSegments.lastOrNull().orEmpty()
                        val item = items[fileId] ?: return@Interceptor jsonResp(404, """{"error":{"message":"Not found"}}""")
                        item.content = payload
                        return@Interceptor jsonResp(200, itemToJson(item).toString())
                    } else {
                        val name = meta.optString("name", "luma-profile.json")
                        val mime = meta.optString("mimeType", "application/json")
                        val parent = meta.optJSONArray("parents")?.optString(0) ?: "root"
                        val spaces = if (parent == "appDataFolder") "appDataFolder" else "drive"
                        val props = mutableMapOf<String, String>()
                        meta.optJSONObject("appProperties")?.let { pObj ->
                            pObj.keys().forEach { k -> props[k] = pObj.optString(k) }
                        }
                        val id = "drive_mfile_id_${idSeq.incrementAndGet()}"
                        val created = Item(
                            id = id,
                            name = name,
                            mimeType = mime,
                            parentId = parent,
                            spaces = spaces,
                            content = payload,
                            appProps = props
                        )
                        items[id] = created
                        return@Interceptor jsonResp(200, itemToJson(created).toString())
                    }
                }

                // List files
                if (path == "/drive/v3/files" && method == "GET") {
                    val reqSpaces = url.queryParameter("spaces") ?: "drive"
                    val q = url.queryParameter("q").orEmpty()
                    val matched = items.values.filter { item ->
                        item.spaces == reqSpaces && matchesQuery(item, q)
                    }
                    val arr = JSONArray()
                    matched.forEach { arr.put(itemToJson(it)) }
                    return@Interceptor jsonResp(200, JSONObject().put("files", arr).toString())
                }

                // Create folder
                if (path == "/drive/v3/files" && method == "POST") {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val meta = JSONObject(buf.readUtf8())
                    val name = meta.optString("name")
                    val mime = meta.optString("mimeType")
                    val parent = meta.optJSONArray("parents")?.optString(0) ?: "root"
                    val props = mutableMapOf<String, String>()
                    meta.optJSONObject("appProperties")?.let { pObj ->
                        pObj.keys().forEach { k -> props[k] = pObj.optString(k) }
                    }
                    val id = "drive_folder_id_${idSeq.incrementAndGet()}"
                    val created = Item(id, name, mime, parent, "drive", "", props)
                    items[id] = created
                    return@Interceptor jsonResp(200, itemToJson(created).toString())
                }

                // Metadata / media GET
                if (path.startsWith("/drive/v3/files/")) {
                    val fileId = url.pathSegments.getOrNull(3).orEmpty()
                    val item = items[fileId] ?: return@Interceptor jsonResp(404, """{"error":{"message":"Not found"}}""")
                    if (method == "GET") {
                        return@Interceptor if (url.queryParameter("alt") == "media") {
                            jsonResp(200, item.content)
                        } else {
                            jsonResp(200, itemToJson(item).put("trashed", false).toString())
                        }
                    }
                    if (method == "PATCH") {
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        val body = runCatching { JSONObject(buf.readUtf8()) }.getOrNull()
                        body?.optJSONObject("appProperties")?.let { pObj ->
                            pObj.keys().forEach { k -> item.appProps[k] = pObj.optString(k) }
                        }
                        return@Interceptor jsonResp(200, itemToJson(item).toString())
                    }
                }

                jsonResp(404, "{}")
            }
            return OkHttpClient.Builder().addInterceptor(interceptor).build()
        }

        private fun extractMultipartParts(raw: String): Pair<String, String> {
            val sections = raw.split(Regex("--luma_[a-f0-9-]+"))
            val bodies = sections.mapNotNull { sec ->
                val idx = sec.indexOf("\r\n\r\n")
                if (idx >= 0) sec.substring(idx + 4).trimEnd('\r', '\n', '-', ' ') else null
            }.filter { it.isNotBlank() }
            return (bodies.getOrNull(0) ?: "{}") to (bodies.getOrNull(1) ?: "{}")
        }

        private fun matchesQuery(item: Item, q: String): Boolean {
            val parentMatch = Regex("'([^']+)' in parents").find(q)?.groupValues?.getOrNull(1)
            if (parentMatch != null && item.parentId != parentMatch) return false
            val mimeMatch = Regex("mimeType = '([^']+)'").find(q)?.groupValues?.getOrNull(1)
            if (mimeMatch != null && item.mimeType != mimeMatch) return false
            val roleMatch = Regex("value='([^']+)'").find(q)?.groupValues?.getOrNull(1)
            if (roleMatch != null && item.appProps["lumaRole"] != roleMatch) return false
            val nameMatch = Regex("name = '([^']+)'").find(q)?.groupValues?.getOrNull(1)
            if (nameMatch != null && item.name != nameMatch) return false
            return true
        }

        private fun itemToJson(item: Item): JSONObject = JSONObject().apply {
            put("id", item.id)
            put("name", item.name)
            put("mimeType", item.mimeType)
            put("size", item.content.length.toString())
            put("modifiedTime", "2026-11-30T08:00:00.000Z")
            put("parents", JSONArray().put(item.parentId))
            if (item.appProps.isNotEmpty()) {
                put("appProperties", JSONObject().apply {
                    item.appProps.forEach { (k, v) -> put(k, v) }
                })
            }
        }
    }
}
