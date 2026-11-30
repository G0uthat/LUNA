package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.cloud.CloudPublicConfig
import com.example.data.local.DocumentEntity
import com.example.data.local.FolioDatabase
import com.example.data.local.LibraryDocumentItem
import com.example.data.local.PlaylistDocumentCrossRef
import com.example.data.local.PlaylistEntity
import com.example.data.model.ReaderFont
import com.example.data.model.ReaderPreferences
import com.example.data.model.ReadingTheme
import com.example.drive.DriveFileEntity
import com.example.drive.DriveFileKind
import com.example.drive.DriveFileSyncStatus
import com.example.drive.DriveRepository
import com.example.drive.DriveSourceEntity
import com.example.drive.DriveSyncMode
import com.example.drive.GoogleDriveAuthManager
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
class DriveWorkspaceTest {

    private lateinit var context: Context
    private lateinit var db: FolioDatabase

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = FolioDatabase.getInstance(context)
        cleanupAll()
    }

    @After
    fun tearDown() = runBlocking {
        cleanupAll()
    }

    private suspend fun cleanupAll() {
        val dao = db.driveDao()
        for (src in dao.getSourcesOnce()) {
            dao.deleteFilesForSource(src.id)
            dao.deleteSourceById(src.id)
        }
        val repo = DriveRepository.getInstance(context)
        repo.vault.clearAuthTokens()
        repo.vault.clearWorkspaceMetadata()
        repo.vault.setFoldersReadOnly(emptySet())
    }

    @Test
    fun workspaceConstantsAndDefaultFullScopes_matchSpecification() {
        assertEquals("LUMA", CloudPublicConfig.LUMA_ROOT_FOLDER_NAME)
        assertEquals("Libros", CloudPublicConfig.LUMA_BOOKS_SUBFOLDER)
        assertEquals("Cuadernos", CloudPublicConfig.LUMA_NOTEBOOKS_SUBFOLDER)
        assertEquals("series.json", CloudPublicConfig.LUMA_SERIES_FILE_NAME)
        assertEquals("config.json", CloudPublicConfig.LUMA_CONFIG_FILE_NAME)

        assertEquals(CloudPublicConfig.GOOGLE_FULL_SCOPES, CloudPublicConfig.DEFAULT_GOOGLE_SCOPES)
        assertTrue(CloudPublicConfig.DEFAULT_GOOGLE_SCOPES.contains(GoogleDriveAuthManager.SCOPE_DRIVE_FULL))
        assertTrue(CloudPublicConfig.DEFAULT_GOOGLE_SCOPES.contains(GoogleDriveAuthManager.SCOPE_DRIVE_APPDATA))
        assertTrue(CloudPublicConfig.DEFAULT_GOOGLE_SCOPES.contains(GoogleDriveAuthManager.SCOPE_OPENID))
        assertTrue(CloudPublicConfig.DEFAULT_GOOGLE_SCOPES.contains(GoogleDriveAuthManager.SCOPE_EMAIL))
        assertTrue(CloudPublicConfig.DEFAULT_GOOGLE_SCOPES.contains(GoogleDriveAuthManager.SCOPE_PROFILE))
    }

    @Test
    fun ensureLumaWorkspaceProvisioned_createsOnceAndIsIdempotentWithoutDuplicates() = runBlocking {
        val server = FakeDriveServer()
        val repo = DriveRepository.createForTesting(context, server.buildClient())
        repo.setNetworkStateForTest(online = true, wifi = true)
        repo.vault.saveClientConfig(clientId = "test-client-id-123", apiKey = "", useMinimalScope = false)
        repo.vault.saveOAuthTokens(
            accessToken = "fake-access-token",
            refreshToken = "fake-refresh-token",
            expiresInSec = 3600L,
            accountEmail = "lector@luma.app"
        )

        val firstRes = repo.ensureLumaWorkspaceProvisioned(forceRefresh = false)
        assertTrue("First provisioning should succeed: ${firstRes.exceptionOrNull()}", firstRes.isSuccess)
        val ws1 = firstRes.getOrThrow()
        assertTrue(ws1.isProvisioned)
        assertEquals("lector@luma.app", ws1.ownerEmail)
        assertEquals(3, server.folderCreateCount.get())

        val sources = db.driveDao().getSourcesOnce()
        val booksSource = sources.firstOrNull { it.folderId == ws1.librosFolderId }
        val notebooksSource = sources.firstOrNull { it.folderId == ws1.cuadernosFolderId }
        assertNotNull(booksSource)
        assertNotNull(notebooksSource)
        assertEquals("LUMA · Libros", booksSource!!.name)
        assertEquals("LUMA · Cuadernos", notebooksSource!!.name)
        assertTrue(booksSource.isDefaultSaveTarget)
        assertFalse(notebooksSource.isDefaultSaveTarget)

        // Second provisioning must reuse IDs with ZERO additional folder creations
        val secondRes = repo.ensureLumaWorkspaceProvisioned(forceRefresh = true)
        assertTrue(secondRes.isSuccess)
        val ws2 = secondRes.getOrThrow()
        assertEquals(ws1.rootFolderId, ws2.rootFolderId)
        assertEquals(ws1.librosFolderId, ws2.librosFolderId)
        assertEquals(ws1.cuadernosFolderId, ws2.cuadernosFolderId)
        assertEquals(ws1.seriesFileId, ws2.seriesFileId)
        assertEquals(ws1.configFileId, ws2.configFileId)
        assertEquals(3, server.folderCreateCount.get())
    }

    @Test
    fun ensureLumaWorkspaceProvisioned_reusesPreexistingLegacyCaseLumaFolderWithoutDuplicating() = runBlocking {
        val existingRootId = "existingLumaRoot99"
        val existingLibrosId = "existingLibrosSub99"
        val server = FakeDriveServer().apply {
            seedItem(
                id = existingRootId,
                name = "Luma",
                mimeType = DriveFileKind.FOLDER_MIME,
                parentId = "root"
            )
            seedItem(
                id = existingLibrosId,
                name = "Libros",
                mimeType = DriveFileKind.FOLDER_MIME,
                parentId = existingRootId
            )
        }
        val repo = DriveRepository.createForTesting(context, server.buildClient())
        repo.setNetworkStateForTest(online = true, wifi = true)
        repo.vault.saveClientConfig(clientId = "test-client-id-123", apiKey = "", useMinimalScope = false)
        repo.vault.saveOAuthTokens("token", "refresh", 3600L, "usuario@luma.app")

        val res = repo.ensureLumaWorkspaceProvisioned(forceRefresh = true)
        assertTrue(res.isSuccess)
        val ws = res.getOrThrow()

        assertEquals(existingRootId, ws.rootFolderId)
        assertEquals(existingLibrosId, ws.librosFolderId)
        assertTrue(ws.cuadernosFolderId.isNotBlank())
        // Only Cuadernos folder should be newly created; LUMA and Libros were reused
        assertEquals(1, server.folderCreateCount.get())
        assertEquals("luma_root", server.items[existingRootId]?.appProps?.get("lumaRole"))
        assertEquals("luma_libros", server.items[existingLibrosId]?.appProps?.get("lumaRole"))
    }

    @Test
    fun legacySourcesArePreservedAsReadOnlyAndFilesMigrateToLumaWorkspace() = runBlocking {
        val legacyFolderId = "legacyFolderId12345"
        val server = FakeDriveServer().apply {
            seedItem(
                id = legacyFolderId,
                name = "Mis PDFs",
                mimeType = DriveFileKind.FOLDER_MIME,
                parentId = "root"
            )
            seedItem(
                id = "legacyBookPdf12345",
                name = "AlgebraLineal.pdf",
                mimeType = "application/pdf",
                parentId = legacyFolderId
            )
            seedItem(
                id = "legacyNoteLuma1234",
                name = "ApuntesClase.luma",
                mimeType = DriveFileKind.LUMA_MIME,
                parentId = legacyFolderId
            )
        }
        val repo = DriveRepository.createForTesting(context, server.buildClient())
        repo.setNetworkStateForTest(online = true, wifi = true)
        repo.vault.saveClientConfig(clientId = "test-client-id-123", apiKey = "", useMinimalScope = false)
        repo.vault.saveOAuthTokens("token", "refresh", 3600L, "migra@luma.app")

        val legacySourceId = db.driveDao().upsertSource(
            DriveSourceEntity(
                name = "Mis PDFs",
                folderId = legacyFolderId,
                folderLink = "https://drive.google.com/drive/folders/$legacyFolderId",
                enabled = true,
                isDefaultSaveTarget = true
            )
        )
        db.driveDao().upsertFiles(
            listOf(
                DriveFileEntity(
                    driveFileId = "legacyBookPdf12345",
                    sourceId = legacySourceId,
                    parentFolderId = legacyFolderId,
                    name = "AlgebraLineal.pdf",
                    mimeType = "application/pdf",
                    syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name
                ),
                DriveFileEntity(
                    driveFileId = "legacyNoteLuma1234",
                    sourceId = legacySourceId,
                    parentFolderId = legacyFolderId,
                    name = "ApuntesClase.luma",
                    mimeType = DriveFileKind.LUMA_MIME,
                    syncStatus = DriveFileSyncStatus.CLOUD_ONLY.name
                )
            )
        )

        val ws = repo.ensureLumaWorkspaceProvisioned(forceRefresh = true).getOrThrow()

        // Pre-existing source is preserved & marked read-only
        val legacyAfter = db.driveDao().getSourceById(legacySourceId)
        assertNotNull(legacyAfter)
        assertTrue(ws.isReadOnlySource(legacyFolderId))
        assertFalse(ws.isReadOnlySource(ws.librosFolderId))

        // Direct writes into legacy read-only source must be blocked
        val tmpBook = File(context.cacheDir, "temp_legacy_test.pdf").apply { writeText("%PDF-1.4") }
        val localDocId = db.folioDao().insertDocument(
            DocumentEntity(
                title = "Temp Book",
                author = "Autor",
                format = "PDF",
                filePath = tmpBook.absolutePath,
                totalUnits = 10
            )
        )
        val blockedUpload = repo.syncDocumentToDrive(localDocId, targetSourceId = legacySourceId)
        assertTrue(blockedUpload.isFailure)
        db.folioDao().deleteDocumentById(localDocId)
        tmpBook.delete()

        // Migrate by moving files -> book goes to LUMA/Libros, notebook goes to LUMA/Cuadernos
        val migratedRes = repo.migrateLegacySourceToLumaWorkspace(legacyAfter!!, moveFiles = true)
        assertTrue("Migration failed: ${migratedRes.exceptionOrNull()}", migratedRes.isSuccess)
        assertEquals(2, migratedRes.getOrThrow())
        assertEquals(ws.librosFolderId, server.items["legacyBookPdf12345"]?.parentId)
        assertEquals(ws.cuadernosFolderId, server.items["legacyNoteLuma1234"]?.parentId)
    }

    @Test
    fun configJsonSerialization_strictlyExcludesSecretsAndPreservesReaderPrefs() {
        val prefs = ReaderPreferences(
            theme = ReadingTheme.SEPIA,
            font = ReaderFont.LEXEND,
            fontSizeSp = 21f,
            aiApiKey = "AIzaSySUPER_SECRET_SHOULD_NEVER_SYNC",
            autoHideNotebookChromeLandscapeOnly = true,
            autoHideNotebookChromeDelaySec = 6
        )
        val jsonStr = DriveRepository.encodeConfigJson(prefs, DriveSyncMode.ALWAYS, updatedAtMs = 123456L)

        assertFalse(jsonStr.contains("aiApiKey"))
        assertFalse(jsonStr.contains("SUPER_SECRET"))
        assertFalse(jsonStr.contains("access_token"))

        val parsed = JSONObject(jsonStr)
        val (decodedPrefs, decodedMode) = DriveRepository.decodeConfigIntoPreferences(
            json = parsed,
            base = ReaderPreferences(aiApiKey = "keep-local-secret"),
            baseSyncMode = DriveSyncMode.MANUAL
        )
        assertEquals(ReadingTheme.SEPIA, decodedPrefs.theme)
        assertEquals(ReaderFont.LEXEND, decodedPrefs.font)
        assertEquals(21f, decodedPrefs.fontSizeSp, 0.01f)
        assertEquals(6, decodedPrefs.autoHideNotebookChromeDelaySec)
        assertEquals(DriveSyncMode.ALWAYS, decodedMode)
        assertEquals("keep-local-secret", decodedPrefs.aiApiKey)
    }

    @Test
    fun seriesJsonMerge_preservesRemoteAndLocalPlaylistsMatchedByTitleAndFormat() {
        val localPl = listOf(
            PlaylistEntity(id = 1L, name = "Física", description = "Apuntes", accentColorHex = 0xFF2563EBL, createdAt = 100L)
        )
        val localDocs = listOf(
            LibraryDocumentItem(
                id = 10L,
                title = "Mecánica Clásica",
                author = "Autor",
                format = "PDF",
                filePath = "/tmp/a.pdf",
                coverImagePath = "",
                progressPercent = 0f,
                totalWords = 1000,
                coverColorHex = 0L,
                badgeTag = "",
                genre = "",
                publisherYear = "",
                lastOpenedAt = 1L
            )
        )
        val refs = listOf(PlaylistDocumentCrossRef(playlistId = 1L, documentId = 10L))
        val remoteJson = """
            {
              "schemaVersion": 1,
              "playlists": [
                {
                  "name": "Literatura",
                  "description": "Clásicos",
                  "accentColorHex": 4286077933,
                  "createdAt": 90,
                  "members": [{"title": "Cien años de soledad", "format": "EPUB"}]
                }
              ]
            }
        """.trimIndent()
        val remote = DriveRepository.decodeSeriesJson(remoteJson)
        val mergedJson = DriveRepository.encodeSeriesSnapshot(localPl, refs, localDocs, remote)
        val roundTrip = DriveRepository.decodeSeriesJson(mergedJson.toString())

        assertEquals(2, roundTrip.size)
        val fisica = roundTrip.first { it.name == "Física" }
        val literatura = roundTrip.first { it.name == "Literatura" }
        assertEquals("Mecánica Clásica", fisica.members.first().title)
        assertEquals("PDF", fisica.members.first().format)
        assertEquals("Cien años de soledad", literatura.members.first().title)
        assertEquals("EPUB", literatura.members.first().format)
    }

    private class FakeDriveServer {
        data class Item(
            val id: String,
            var name: String,
            val mimeType: String,
            var parentId: String,
            val createdTimeMs: Long,
            var modifiedTimeMs: Long = createdTimeMs,
            var content: String = "",
            val appProps: MutableMap<String, String> = mutableMapOf()
        )

        val items = LinkedHashMap<String, Item>()
        val folderCreateCount = AtomicInteger(0)
        private val idSeq = AtomicInteger(1000)
        private val pendingResumable = LinkedHashMap<String, Triple<String?, String, String>>() // uploadId -> (existingId, name, parentId)

        fun seedItem(
            id: String,
            name: String,
            mimeType: String,
            parentId: String,
            content: String = "",
            appProps: Map<String, String> = emptyMap()
        ) {
            items[id] = Item(
                id = id,
                name = name,
                mimeType = mimeType,
                parentId = parentId,
                createdTimeMs = 1700000000000L + idSeq.incrementAndGet(),
                content = content,
                appProps = appProps.toMutableMap()
            )
        }

        fun buildClient(): OkHttpClient {
            val interceptor = Interceptor { chain ->
                val req = chain.request()
                val url = req.url
                val path = url.encodedPath
                val method = req.method

                fun jsonResp(code: Int, body: String, location: String? = null): Response {
                    val b = Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code in 200..299) "OK" else "ERR")
                        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    if (location != null) b.header("Location", location)
                    return b.build()
                }

                // 1. Resumable upload PUT
                if (url.host == "upload.test" && method == "PUT") {
                    val sessionKey = url.pathSegments.last()
                    val target = pendingResumable[sessionKey]
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val rawText = buf.readUtf8()
                    val existingId = target?.first
                    val item = if (existingId != null && items.containsKey(existingId)) {
                        items[existingId]!!.also {
                            it.content = rawText
                            it.modifiedTimeMs = System.currentTimeMillis()
                        }
                    } else {
                        val newId = "driveFile_${idSeq.incrementAndGet()}"
                        Item(
                            id = newId,
                            name = target?.second ?: "file.json",
                            mimeType = "application/json",
                            parentId = target?.third ?: "root",
                            createdTimeMs = System.currentTimeMillis(),
                            content = rawText
                        ).also { items[newId] = it }
                    }
                    return@Interceptor jsonResp(200, itemToJson(item).toString())
                }

                // 2. Resumable upload init
                if (path.startsWith("/upload/drive/v3/files")) {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val meta = JSONObject(buf.readUtf8())
                    val existingId = if (method == "PATCH") url.pathSegments.lastOrNull() else null
                    val name = meta.optString("name", "unnamed.json")
                    val parentId = meta.optJSONArray("parents")?.optString(0).orEmpty()
                    val sessionId = "sess_${idSeq.incrementAndGet()}"
                    pendingResumable[sessionId] = Triple(existingId, name, parentId)
                    return@Interceptor jsonResp(200, "{}", location = "https://upload.test/session/$sessionId")
                }

                // 3. List / query files
                if (path == "/drive/v3/files" && method == "GET") {
                    val q = url.queryParameter("q").orEmpty()
                    val matched = items.values.filter { item -> matchesQuery(item, q) }
                        .sortedBy { it.createdTimeMs }
                    val arr = JSONArray()
                    matched.forEach { arr.put(itemToJson(it)) }
                    return@Interceptor jsonResp(200, JSONObject().put("files", arr).toString())
                }

                // 4. Create folder / file metadata
                if (path == "/drive/v3/files" && method == "POST") {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val meta = JSONObject(buf.readUtf8())
                    val name = meta.optString("name")
                    val mime = meta.optString("mimeType")
                    val parentId = meta.optJSONArray("parents")?.optString(0) ?: "root"
                    val propsJson = meta.optJSONObject("appProperties")
                    val props = mutableMapOf<String, String>()
                    propsJson?.keys()?.forEach { k -> props[k] = propsJson.optString(k) }
                    if (mime == DriveFileKind.FOLDER_MIME) {
                        folderCreateCount.incrementAndGet()
                    }
                    val id = "driveGen_${idSeq.incrementAndGet()}"
                    val created = Item(
                        id = id,
                        name = name,
                        mimeType = mime,
                        parentId = parentId,
                        createdTimeMs = System.currentTimeMillis(),
                        appProps = props
                    )
                    items[id] = created
                    return@Interceptor jsonResp(200, itemToJson(created).toString())
                }

                // 5. File GET / PATCH / COPY
                if (path.startsWith("/drive/v3/files/")) {
                    val segments = url.pathSegments // ["drive", "v3", "files", id, ...]
                    val fileId = segments.getOrNull(3).orEmpty()
                    val item = items[fileId] ?: return@Interceptor jsonResp(404, """{"error":{"message":"Not found"}}""")

                    if (method == "GET") {
                        return@Interceptor if (url.queryParameter("alt") == "media") {
                            jsonResp(200, item.content)
                        } else {
                            jsonResp(200, itemToJson(item).put("trashed", false).toString())
                        }
                    }

                    if (method == "PATCH") {
                        val addParents = url.queryParameter("addParents").orEmpty()
                        if (addParents.isNotBlank()) {
                            item.parentId = addParents
                        }
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        val bodyStr = buf.readUtf8()
                        if (bodyStr.isNotBlank()) {
                            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                            json?.optString("name")?.takeIf { it.isNotBlank() }?.let { item.name = it }
                            val props = json?.optJSONObject("appProperties")
                            props?.keys()?.forEach { k -> item.appProps[k] = props.optString(k) }
                        }
                        item.modifiedTimeMs = System.currentTimeMillis()
                        return@Interceptor jsonResp(200, itemToJson(item).toString())
                    }
                }

                jsonResp(404, "{}")
            }
            return OkHttpClient.Builder().addInterceptor(interceptor).build()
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
            put("modifiedTime", "2026-11-28T15:00:00Z")
            put("parents", JSONArray().put(item.parentId))
            if (item.appProps.isNotEmpty()) {
                put("appProperties", JSONObject().apply {
                    item.appProps.forEach { (k, v) -> put(k, v) }
                })
            }
        }
    }
}
