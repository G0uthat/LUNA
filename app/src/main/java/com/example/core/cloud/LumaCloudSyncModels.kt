package com.example.core.cloud

import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure models, timestamp utilities, conflict resolvers, device-type detection, and
 * non-blocking mutation bus for full `luma-profile.json` cloud synchronization.
 */
data class LumaSyncedBook(
    val syncKey: String,
    val title: String,
    val author: String = "",
    val format: String = "PDF",
    val totalUnits: Int = 1,
    val currentUnit: Int = 0,
    val progressPercent: Float = 0f,
    val totalWords: Int = 0,
    val coverColorHex: Long = 0xFF2B64F5L,
    val badgeTag: String = "",
    val genre: String = "",
    val publisherYear: String = "",
    val synopsis: String = "",
    val isFavorite: Boolean = false,
    val driveFileId: String = "",
    val fileSizeBytes: Long = 0L,
    val lastOpenedAt: Long = 0L,
    val addedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val deletedAt: Long = 0L
) {
    val effectiveTimestamp: Long get() = maxOf(updatedAt, deletedAt)

    fun toJson(): JSONObject = JSONObject().apply {
        put("syncKey", syncKey)
        put("title", title)
        put("author", author)
        put("format", format)
        put("totalUnits", totalUnits)
        put("currentUnit", currentUnit)
        put("progressPercent", progressPercent.toDouble())
        put("totalWords", totalWords)
        put("coverColorHex", coverColorHex)
        put("badgeTag", badgeTag)
        put("genre", genre)
        put("publisherYear", publisherYear)
        put("synopsis", synopsis.take(1500))
        put("isFavorite", isFavorite)
        if (driveFileId.isNotBlank()) put("fileId", driveFileId)
        put("driveFileId", driveFileId)
        put("fileSizeBytes", fileSizeBytes)
        put("lastOpenedAt", lastOpenedAt)
        put("addedAt", addedAt)
        put("updatedAt", updatedAt)
        put("updatedAtIso", formatIsoTimestamp(updatedAt))
        if (deletedAt > 0L) put("deletedAt", deletedAt)
    }

    companion object {
        fun buildSyncKey(title: String, format: String): String =
            "${title.trim().lowercase()}::${format.trim().uppercase()}"

        fun fromJson(obj: JSONObject): LumaSyncedBook? {
            val title = sanitizePlainText(obj.optString("title"), 160)
            val format = sanitizePlainText(obj.optString("format", "PDF"), 16).uppercase().ifBlank { "PDF" }
            val rawKey = sanitizePlainText(obj.optString("syncKey"), 200)
            val syncKey = rawKey.ifBlank {
                if (title.isBlank()) return null else buildSyncKey(title, format)
            }
            val driveId = sanitizePlainText(
                obj.optString("driveFileId").ifBlank { obj.optString("fileId") },
                140
            )
            val updated = parseIsoOrEpochTimestamp(obj.opt("updatedAt"))
                .takeIf { it > 0L }
                ?: parseIsoOrEpochTimestamp(obj.opt("updatedAtIso"))
            val lastOpened = parseIsoOrEpochTimestamp(obj.opt("lastOpenedAt"))
            return LumaSyncedBook(
                syncKey = syncKey,
                title = title.ifBlank { syncKey.substringBefore("::") },
                author = sanitizePlainText(obj.optString("author"), 120),
                format = format,
                totalUnits = obj.optInt("totalUnits", 1).coerceAtLeast(1),
                currentUnit = obj.optInt("currentUnit", 0).coerceAtLeast(0),
                progressPercent = obj.optDouble("progressPercent", 0.0).toFloat().coerceIn(0f, 1f),
                totalWords = obj.optInt("totalWords", 0).coerceAtLeast(0),
                coverColorHex = obj.optLong("coverColorHex", 0xFF2B64F5L),
                badgeTag = sanitizePlainText(obj.optString("badgeTag"), 40),
                genre = sanitizePlainText(obj.optString("genre"), 60),
                publisherYear = sanitizePlainText(obj.optString("publisherYear"), 16),
                synopsis = sanitizePlainText(obj.optString("synopsis"), 1500),
                isFavorite = obj.optBoolean("isFavorite", false),
                driveFileId = driveId,
                fileSizeBytes = obj.optLong("fileSizeBytes", 0L).coerceAtLeast(0L),
                lastOpenedAt = lastOpened,
                addedAt = parseIsoOrEpochTimestamp(obj.opt("addedAt")),
                updatedAt = updated,
                deletedAt = parseIsoOrEpochTimestamp(obj.opt("deletedAt"))
            )
        }
    }
}

data class LumaSyncedBookmark(
    val key: String,
    val bookKey: String,
    val locationKey: String,
    val unitIndex: Int,
    val label: String,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long = 0L
) {
    val effectiveTimestamp: Long get() = maxOf(updatedAt, deletedAt, createdAt)

    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("bookKey", bookKey)
        put("locationKey", locationKey)
        put("unitIndex", unitIndex)
        put("label", label)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (deletedAt > 0L) put("deletedAt", deletedAt)
    }

    companion object {
        fun buildKey(bookKey: String, locationKey: String): String =
            "$bookKey|${locationKey.trim()}"

        fun fromJson(obj: JSONObject): LumaSyncedBookmark? {
            val bookKey = sanitizePlainText(obj.optString("bookKey"), 200)
            val loc = sanitizePlainText(obj.optString("locationKey"), 160)
            if (bookKey.isBlank() || loc.isBlank()) return null
            val key = sanitizePlainText(obj.optString("key"), 360).ifBlank { buildKey(bookKey, loc) }
            val created = parseIsoOrEpochTimestamp(obj.opt("createdAt"))
            val updated = parseIsoOrEpochTimestamp(obj.opt("updatedAt")).takeIf { it > 0L } ?: created
            return LumaSyncedBookmark(
                key = key,
                bookKey = bookKey,
                locationKey = loc,
                unitIndex = obj.optInt("unitIndex", 0).coerceAtLeast(0),
                label = sanitizePlainText(obj.optString("label"), 160),
                createdAt = created,
                updatedAt = updated,
                deletedAt = parseIsoOrEpochTimestamp(obj.opt("deletedAt"))
            )
        }
    }
}

data class LumaSyncedHighlight(
    val key: String,
    val bookKey: String,
    val locationKey: String,
    val chapterIndex: Int,
    val blockIndex: Int,
    val startChar: Int,
    val endChar: Int,
    val quotedText: String,
    val colorArgb: Long,
    val noteText: String,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long = 0L
) {
    val effectiveTimestamp: Long get() = maxOf(updatedAt, deletedAt, createdAt)

    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("bookKey", bookKey)
        put("locationKey", locationKey)
        put("chapterIndex", chapterIndex)
        put("blockIndex", blockIndex)
        put("startChar", startChar)
        put("endChar", endChar)
        put("quotedText", quotedText.take(1500))
        put("colorArgb", colorArgb)
        put("noteText", noteText.take(2000))
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (deletedAt > 0L) put("deletedAt", deletedAt)
    }

    companion object {
        fun buildKey(
            bookKey: String,
            locationKey: String,
            chapterIndex: Int,
            blockIndex: Int,
            startChar: Int,
            endChar: Int
        ): String = "$bookKey|${locationKey.trim()}|$chapterIndex|$blockIndex|$startChar|$endChar"

        fun fromJson(obj: JSONObject): LumaSyncedHighlight? {
            val bookKey = sanitizePlainText(obj.optString("bookKey"), 200)
            val loc = sanitizePlainText(obj.optString("locationKey"), 160)
            if (bookKey.isBlank()) return null
            val ch = obj.optInt("chapterIndex", 0)
            val bl = obj.optInt("blockIndex", 0)
            val st = obj.optInt("startChar", 0)
            val en = obj.optInt("endChar", 0)
            val key = sanitizePlainText(obj.optString("key"), 400)
                .ifBlank { buildKey(bookKey, loc, ch, bl, st, en) }
            val created = parseIsoOrEpochTimestamp(obj.opt("createdAt"))
            val updated = parseIsoOrEpochTimestamp(obj.opt("updatedAt")).takeIf { it > 0L } ?: created
            return LumaSyncedHighlight(
                key = key,
                bookKey = bookKey,
                locationKey = loc,
                chapterIndex = ch,
                blockIndex = bl,
                startChar = st,
                endChar = en,
                quotedText = sanitizePlainText(obj.optString("quotedText"), 1500),
                colorArgb = obj.optLong("colorArgb", 0x66FACC15L),
                noteText = sanitizePlainText(obj.optString("noteText"), 2000),
                createdAt = created,
                updatedAt = updated,
                deletedAt = parseIsoOrEpochTimestamp(obj.opt("deletedAt"))
            )
        }
    }
}

data class LumaSyncedPlaylist(
    val key: String,
    val name: String,
    val description: String = "",
    val accentColorHex: Long = 0xFF2B64F5L,
    val memberBookKeys: List<String> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val deletedAt: Long = 0L
) {
    val effectiveTimestamp: Long get() = maxOf(updatedAt, deletedAt, createdAt)

    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("name", name)
        put("description", description)
        put("accentColorHex", accentColorHex)
        put("memberBookKeys", JSONArray().apply { memberBookKeys.forEach { put(it) } })
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (deletedAt > 0L) put("deletedAt", deletedAt)
    }

    companion object {
        fun buildKey(name: String): String = name.trim().lowercase()

        fun fromJson(obj: JSONObject): LumaSyncedPlaylist? {
            val name = sanitizePlainText(obj.optString("name"), 120)
            val key = sanitizePlainText(obj.optString("key"), 120).ifBlank {
                if (name.isBlank()) return null else buildKey(name)
            }
            val arr = obj.optJSONArray("memberBookKeys")
            val members = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val k = sanitizePlainText(arr.optString(i), 200)
                        if (k.isNotBlank()) add(k)
                    }
                }
            }
            val created = parseIsoOrEpochTimestamp(obj.opt("createdAt"))
            val updated = parseIsoOrEpochTimestamp(obj.opt("updatedAt")).takeIf { it > 0L } ?: created
            return LumaSyncedPlaylist(
                key = key,
                name = name.ifBlank { key },
                description = sanitizePlainText(obj.optString("description"), 400),
                accentColorHex = obj.optLong("accentColorHex", 0xFF2B64F5L),
                memberBookKeys = members.distinct(),
                createdAt = created,
                updatedAt = updated,
                deletedAt = parseIsoOrEpochTimestamp(obj.opt("deletedAt"))
            )
        }
    }
}

data class LumaSyncedNotebook(
    val syncKey: String,
    val title: String,
    val pageTemplate: String = "BLANK",
    val pageWidthPx: Int = 1480,
    val pageHeightPx: Int = 2092,
    val driveFileId: String = "",
    val isFavorite: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val deletedAt: Long = 0L
) {
    val effectiveTimestamp: Long get() = maxOf(updatedAt, deletedAt, createdAt)

    fun toJson(): JSONObject = JSONObject().apply {
        put("syncKey", syncKey)
        put("title", title)
        put("pageTemplate", pageTemplate)
        put("pageWidthPx", pageWidthPx)
        put("pageHeightPx", pageHeightPx)
        if (driveFileId.isNotBlank()) put("fileId", driveFileId)
        put("driveFileId", driveFileId)
        put("isFavorite", isFavorite)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        put("updatedAtIso", formatIsoTimestamp(updatedAt))
        if (deletedAt > 0L) put("deletedAt", deletedAt)
    }

    companion object {
        fun buildSyncKey(title: String): String = title.trim().lowercase()

        fun fromJson(obj: JSONObject): LumaSyncedNotebook? {
            val title = sanitizePlainText(obj.optString("title"), 140)
            val syncKey = sanitizePlainText(obj.optString("syncKey"), 160).ifBlank {
                if (title.isBlank()) return null else buildSyncKey(title)
            }
            val driveId = sanitizePlainText(
                obj.optString("driveFileId").ifBlank { obj.optString("fileId") },
                140
            )
            val created = parseIsoOrEpochTimestamp(obj.opt("createdAt"))
            val updated = parseIsoOrEpochTimestamp(obj.opt("updatedAt")).takeIf { it > 0L } ?: created
            return LumaSyncedNotebook(
                syncKey = syncKey,
                title = title.ifBlank { syncKey },
                pageTemplate = sanitizePlainText(obj.optString("pageTemplate", "BLANK"), 32),
                pageWidthPx = obj.optInt("pageWidthPx", 1480).coerceAtLeast(320),
                pageHeightPx = obj.optInt("pageHeightPx", 2092).coerceAtLeast(320),
                driveFileId = driveId,
                isFavorite = obj.optBoolean("isFavorite", false),
                createdAt = created,
                updatedAt = updated,
                deletedAt = parseIsoOrEpochTimestamp(obj.opt("deletedAt"))
            )
        }
    }
}

data class LumaSyncedFavorite(
    val key: String,
    val isFavorite: Boolean,
    val updatedAt: Long
)

/**
 * Conflict resolver for reading progress: preserves the highest progress fraction
 * (and on equal progress, picks the most recently updated / higher unit index).
 */
fun resolveReadingProgress(
    localProgress: Float,
    localUnit: Int,
    localUpdatedAt: Long,
    remoteProgress: Float,
    remoteUnit: Int,
    remoteUpdatedAt: Long
): Triple<Float, Int, Long> {
    val lp = localProgress.coerceIn(0f, 1f)
    val rp = remoteProgress.coerceIn(0f, 1f)
    return when {
        rp > lp + 0.001f -> Triple(rp, remoteUnit, maxOf(localUpdatedAt, remoteUpdatedAt))
        lp > rp + 0.001f -> Triple(lp, localUnit, maxOf(localUpdatedAt, remoteUpdatedAt))
        remoteUnit > localUnit -> Triple(rp, remoteUnit, maxOf(localUpdatedAt, remoteUpdatedAt))
        localUnit > remoteUnit -> Triple(lp, localUnit, maxOf(localUpdatedAt, remoteUpdatedAt))
        remoteUpdatedAt > localUpdatedAt -> Triple(rp, remoteUnit, remoteUpdatedAt)
        else -> Triple(lp, localUnit, localUpdatedAt)
    }
}

/**
 * Detects user-friendly device name and platform label.
 * When [userAgent] is provided (e.g. from WebView/desktop/sync manifest), parses
 * "Celular Android", "iPhone", "iPad", "PC Windows", "Mac", "PC Linux".
 * Otherwise falls back to Android device heuristics ("Celular Android · <Model>").
 */
fun detectDeviceNameAndPlatform(
    userAgent: String? = null,
    model: String = Build.MODEL.orEmpty(),
    manufacturer: String = Build.MANUFACTURER.orEmpty(),
    isTablet: Boolean = false
): Pair<String, String> {
    val ua = userAgent?.trim().orEmpty()
    if (ua.isNotBlank()) {
        val lower = ua.lowercase(Locale.US)
        when {
            lower.contains("iphone") -> return "iPhone" to "iOS"
            lower.contains("ipad") -> return "iPad" to "iPadOS"
            lower.contains("windows") -> return "PC Windows" to "Windows"
            lower.contains("macintosh") || lower.contains("mac os x") -> return "Mac" to "macOS"
            lower.contains("android") -> {
                val label = if (lower.contains("tablet") || isTablet) "Tablet Android" else "Celular Android"
                val suffix = formatCleanAndroidModel(model, manufacturer)
                return (if (suffix.isNotBlank()) "$label ($suffix)" else label) to "Android"
            }
            lower.contains("linux") && !lower.contains("android") -> return "PC Linux" to "Linux"
        }
    }

    val baseLabel = if (isTablet) "Tablet Android" else "Celular Android"
    val cleanModel = formatCleanAndroidModel(model, manufacturer)
    val finalName = if (cleanModel.isNotBlank()) "$baseLabel ($cleanModel)" else baseLabel
    return sanitizePlainText(finalName, 60) to "Android"
}

private fun formatCleanAndroidModel(model: String, manufacturer: String): String {
    val cleanModel = sanitizePlainText(model, 40)
    val cleanMfg = sanitizePlainText(manufacturer, 24)
    if (cleanModel.isBlank() ||
        cleanModel.equals("unknown", ignoreCase = true) ||
        cleanModel.contains("robolectric", ignoreCase = true) ||
        cleanModel.startsWith("sdk_gphone", ignoreCase = true) ||
        cleanModel.contains("emulator", ignoreCase = true)
    ) {
        return ""
    }
    return if (cleanMfg.isNotBlank() && !cleanModel.startsWith(cleanMfg, ignoreCase = true)) {
        "$cleanMfg $cleanModel"
    } else {
        cleanModel
    }
}

fun formatIsoTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return fmt.format(Date(epochMs))
}

fun parseIsoOrEpochTimestamp(raw: Any?): Long {
    return when (raw) {
        is Number -> raw.toLong().coerceAtLeast(0L)
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0L
            trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
            val formats = arrayOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX"
            )
            for (pattern in formats) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(trimmed)?.time
                }.getOrNull()
                if (parsed != null && parsed > 0L) return parsed
            }
            0L
        }
        else -> 0L
    }
}

fun formatRelativeSyncTime(
    lastSyncedAtMs: Long,
    nowMs: Long = System.currentTimeMillis()
): String {
    if (lastSyncedAtMs <= 0L) return "Sin sincronizar aún"
    val diffMs = (nowMs - lastSyncedAtMs).coerceAtLeast(0L)
    val diffMin = diffMs / 60_000L
    return when {
        diffMin < 1L -> "Sincronizado hace unos segundos"
        diffMin == 1L -> "Sincronizado hace 1 min"
        diffMin < 60L -> "Sincronizado hace $diffMin min"
        diffMin < 1440L -> {
            val hours = diffMin / 60L
            if (hours == 1L) "Sincronizado hace 1 h" else "Sincronizado hace $hours h"
        }
        else -> {
            val days = diffMin / 1440L
            if (days == 1L) "Sincronizado hace 1 día" else "Sincronizado hace $days días"
        }
    }
}

/**
 * Lightweight mutation bus so local edits (books, progress, bookmarks, highlights/notes,
 * notebooks, themes, favorites) automatically trigger debounced Drive sync, while remote pulls
 * suppress echo loops cleanly.
 */
object LumaCloudSyncBus {
    private const val TAG = "LumaCloudSync"
    @PublishedApi
    internal val applyingDepth = AtomicInteger(0)
    private val _mutations = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val mutations: SharedFlow<String> = _mutations.asSharedFlow()

    val isApplyingRemoteSync: Boolean
        get() = applyingDepth.get() > 0

    inline fun <T> runWithoutEcho(block: () -> T): T {
        applyingDepth.incrementAndGet()
        return try {
            block()
        } finally {
            applyingDepth.decrementAndGet()
        }
    }

    fun notifyLocalMutation(area: String) {
        if (isApplyingRemoteSync) return
        Log.d(TAG, "Local mutation queued for debounced sync: area=$area")
        _mutations.tryEmit(area)
    }
}
