package com.example.core.cloud

import com.example.BuildConfig

/**
 * Feature flags controlling which cloud providers appear in Welcome, Mi cuenta, and Fuentes.
 * In Beta, only Google Drive is active; Microsoft (OneDrive) and Terabox remain compiled
 * behind their flags and appear automatically with identical UI once enabled.
 */
object CloudFeatureFlags {
    const val googleDrive: Boolean = true
    const val microsoft: Boolean = false
    const val terabox: Boolean = false
}

/**
 * Public-only client configuration (ZERO client secrets are ever stored in app code).
 * Reads the Google OAuth Client ID strictly from build/environment configuration (`VITE_GOOGLE_CLIENT_ID`
 * in `.env` / AI Studio Secrets via `BuildConfig.VITE_GOOGLE_CLIENT_ID`). Users are never asked to enter it.
 */
object CloudPublicConfig {
    const val DEFAULT_MICROSOFT_CLIENT_ID: String = ""

    const val APP_BETA_VERSION: String = "Beta 1.0"
    const val MAX_SYNC_DEVICES: Int = 5
    const val BETA_FEEDBACK_FORM_URL: String = "https://forms.gle/luma-beta-feedback"

    // Standard folder & metadata file names inside the user's own cloud storage
    const val LUMA_ROOT_FOLDER_NAME: String = "LUMA"
    const val LUMA_BOOKS_SUBFOLDER: String = "Libros"
    const val LUMA_NOTEBOOKS_SUBFOLDER: String = "Cuadernos"
    const val LUMA_SERIES_FILE_NAME: String = "series.json"
    const val LUMA_CONFIG_FILE_NAME: String = "config.json"
    const val LUMA_SERIES_SUBFOLDER: String = "Series"
    const val LUMA_INDEX_FILE_NAME: String = "luma-index.json"
    const val LUMA_PROFILE_FILE_NAME: String = "luma-profile.json"

    // Minimal drive.file scope reference (cannot list files uploaded outside this app via Drive web/PC)
    val GOOGLE_MINIMAL_SCOPES: List<String> = listOf(
        "openid",
        "email",
        "profile",
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/drive.appdata"
    )

    // Full Google Drive + appdata scopes required so Luma can auto-discover/reuse LUMA/,
    // list books uploaded externally from PC/Drive web into LUMA/Libros, and sync across 5 devices.
    val GOOGLE_FULL_SCOPES: List<String> = listOf(
        "openid",
        "email",
        "profile",
        "https://www.googleapis.com/auth/drive",
        "https://www.googleapis.com/auth/drive.appdata"
    )

    val DEFAULT_GOOGLE_SCOPES: List<String> = GOOGLE_FULL_SCOPES

    fun resolveGoogleClientIdWithSource(): Pair<String, String> {
        val androidSpecific = sanitizeClientId(BuildConfig.ANDROID_GOOGLE_CLIENT_ID)
        if (androidSpecific.isNotBlank()) {
            return androidSpecific to "ANDROID_GOOGLE_CLIENT_ID"
        }
        val viteFallback = sanitizeClientId(BuildConfig.VITE_GOOGLE_CLIENT_ID)
        if (viteFallback.isNotBlank()) {
            return viteFallback to "VITE_GOOGLE_CLIENT_ID"
        }
        return "" to "NONE"
    }

    fun resolveGoogleClientId(): String = resolveGoogleClientIdWithSource().first

    fun maskClientId(clientId: String): String {
        val trimmed = clientId.trim()
        if (trimmed.isBlank()) return "<empty>"
        return if (trimmed.length <= 18) trimmed else "${trimmed.take(14)}…${trimmed.takeLast(12)}"
    }

    private fun sanitizeClientId(raw: String): String {
        val configured = raw.trim()
        if (configured.isBlank() ||
            configured.startsWith("YOUR_", ignoreCase = true) ||
            configured.startsWith("MY_", ignoreCase = true)
        ) {
            return ""
        }
        return configured
    }
}
