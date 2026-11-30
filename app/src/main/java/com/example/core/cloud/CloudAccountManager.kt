package com.example.core.cloud

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import com.example.drive.DriveApiException
import com.example.drive.DriveRepository
import com.example.drive.DriveSyncMode
import com.example.drive.GoogleDriveAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real-time visual & behavioral state of the global Sync button in Library, Reader, and Notebooks.
 */
enum class CloudSyncButtonState {
    /** User skipped sign-in / signed out: muted, greyed out, low opacity, NO X icon, tap opens tooltip. */
    DISABLED_OFFLINE_ACCOUNT,
    /** Signed in and everything is up to date (check icon). */
    SYNCED,
    /** Signed in and actively uploading/downloading/refreshing (spinning animation). */
    SYNCING,
    /** Signed in with pending queued local edits (warning dot). */
    PENDING,
    /** Signed in but last sync failed or token expired (soft red indicator). */
    ERROR,
    /** Signed in while device has no internet: cloud-off icon, never blocks editing, queues changes. */
    NO_INTERNET
}

data class CloudErrorLogEntry(
    val timestampMs: Long,
    val area: String,
    val message: String
)

data class CloudAccountUiState(
    val hasCompletedWelcome: Boolean = false,
    val skippedWelcomeOffline: Boolean = false,
    val isSignedIn: Boolean = false,
    val activeProvider: CloudProviderId? = null,
    val user: CloudUserProfile? = null,
    val editableProfileName: String = "",
    val entitlement: EntitlementSnapshot = EntitlementSnapshot(
        plan = EntitlementPlan.FREE,
        badgeLabel = "Modo sin conexión",
        isBetaFullAccess = false
    ),
    val currentDeviceId: String = "",
    val currentDeviceName: String = "",
    val connectedDevices: List<CloudDeviceInfo> = emptyList(),
    val isOnline: Boolean = true,
    val pendingQueueCount: Int = 0,
    val lastSyncedAtMs: Long = 0L,
    val lastErrorMessage: String? = null,
    val tokenExpiredNeedsRelogin: Boolean = false,
    val syncButtonState: CloudSyncButtonState = CloudSyncButtonState.DISABLED_OFFLINE_ACCOUNT,
    val hasConfiguredClientId: Boolean = false,
    val isAuthClientReady: Boolean = false,
    val isLaunchingSignIn: Boolean = false,
    val syncMode: DriveSyncMode = DriveSyncMode.MANUAL,
    val favoriteBookKeys: Set<String> = emptySet()
)

/**
 * Single source of truth for cloud auth, device registration (max 5), `luma-profile.json`
 * cross-device synchronization, favorites, and real-time Sync UI state.
 */
@OptIn(FlowPreview::class)
class CloudAccountManager private constructor(
    private val appContext: Context,
    private val driveRepo: DriveRepository,
    private val entitlementService: EntitlementService = BetaEntitlementService()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val profileSyncEngine = LumaProfileSyncEngine(appContext, driveRepo)

    val googleProvider: StorageProvider = GoogleDriveStorageProvider(driveRepo)
    val oneDriveProvider: StorageProvider = OneDriveStorageProvider()
    val teraboxProvider: StorageProvider = TeraboxStorageProvider()

    val availableProviders: List<StorageProvider>
        get() = listOf(googleProvider, oneDriveProvider, teraboxProvider)
            .filter { it.isEnabledByFeatureFlag }

    private val _hasCompletedWelcome = MutableStateFlow(prefs.getBoolean(KEY_WELCOME_DONE, false))
    private val _skippedOffline = MutableStateFlow(prefs.getBoolean(KEY_SKIPPED_OFFLINE, false))
    private val _customDisplayName = MutableStateFlow(prefs.getString(KEY_PROFILE_NAME, "").orEmpty())
    private val _currentDeviceId: String = getOrCreateDeviceId()
    private val _currentDeviceName = MutableStateFlow(getOrCreateDeviceName())
    private val _devices = MutableStateFlow(loadStoredDevices())
    private val _errorLogs = MutableStateFlow<List<CloudErrorLogEntry>>(emptyList())
    private val _manualError = MutableStateFlow<String?>(null)
    private val _isAuthClientReady = MutableStateFlow(false)
    private val _isLaunchingSignIn = MutableStateFlow(false)
    private val _isProfileSyncing = MutableStateFlow(false)
    private val _awaitingOAuthCallback = AtomicBoolean(false)
    private val _isProcessingOAuthCallback = AtomicBoolean(false)

    @Volatile
    private var heartbeatJob: Job? = null

    val errorLogs: StateFlow<List<CloudErrorLogEntry>> = _errorLogs.asStateFlow()
    val workspaceState: StateFlow<com.example.drive.LumaDriveWorkspaceState> = driveRepo.workspaceState

    private val localProfileSliceFlow = combine(
        _hasCompletedWelcome,
        _skippedOffline,
        _customDisplayName,
        _currentDeviceName,
        _devices
    ) { welcomeDone, skipped, customName, devName, devs ->
        LocalProfileSlice(welcomeDone, skipped, customName, devName, devs)
    }

    private val authUiExtraSliceFlow = combine(
        driveRepo.statusMessage,
        _manualError,
        _isAuthClientReady,
        _isLaunchingSignIn,
        _isProfileSyncing
    ) { repoMsg, manualErr, authReady, launching, profileSyncing ->
        AuthUiExtraSlice(repoMsg, manualErr, authReady, launching, profileSyncing)
    }

    private val vaultSyncSliceFlow = combine(
        driveRepo.vault.lastProfileSyncedAtMs,
        driveRepo.vault.favoriteBooksState
    ) { lastSyncedMs, favMap ->
        VaultSyncSlice(
            lastSyncedAtMs = lastSyncedMs,
            favoriteKeys = favMap.entries.filter { it.value.first }.map { it.key }.toSet()
        )
    }

    val uiState: StateFlow<CloudAccountUiState> = combine(
        localProfileSliceFlow,
        driveRepo.authSnapshot,
        driveRepo.isOnline,
        driveRepo.isSyncing,
        driveRepo.isRefreshing,
        driveRepo.syncQueue,
        authUiExtraSliceFlow,
        vaultSyncSliceFlow
    ) { arr ->
        val local = arr[0] as LocalProfileSlice
        val auth = arr[1] as com.example.drive.DriveAuthSnapshot
        val isOnline = arr[2] as Boolean
        val isSyncing = arr[3] as Boolean
        val isRefreshing = arr[4] as Boolean
        @Suppress("UNCHECKED_CAST")
        val queue = arr[5] as List<com.example.drive.DriveSyncTaskEntity>
        val extra = arr[6] as AuthUiExtraSlice
        val vaultSlice = arr[7] as VaultSyncSlice

        val isSignedIn = auth.isSignedIn
        val tokenExpired = isSignedIn &&
            auth.tokenExpiresAtMs > 0L &&
            System.currentTimeMillis() >= auth.tokenExpiresAtMs &&
            !auth.hasRefreshToken

        val email = auth.accountEmail.ifBlank { "" }
        val fallbackName = email.substringBefore('@')
            .replace('.', ' ')
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Usuario Luma" }
        val resolvedName = local.customDisplayName.ifBlank { fallbackName }

        val user = if (isSignedIn) {
            CloudUserProfile(
                userId = "google:${email.lowercase().ifBlank { _currentDeviceId }}",
                provider = CloudProviderId.GOOGLE_DRIVE,
                email = email.ifBlank { "Cuenta Google conectada" },
                displayName = resolvedName
            )
        } else null

        val entitlement = if (isSignedIn) {
            EntitlementSnapshot(
                plan = EntitlementPlan.PREMIUM,
                badgeLabel = "Beta – acceso completo",
                expiresAtMs = null,
                minVersion = CloudPublicConfig.APP_BETA_VERSION,
                maxDevices = CloudPublicConfig.MAX_SYNC_DEVICES,
                isBetaFullAccess = true
            )
        } else {
            EntitlementSnapshot(
                plan = EntitlementPlan.FREE,
                badgeLabel = "Modo sin conexión",
                expiresAtMs = null,
                minVersion = CloudPublicConfig.APP_BETA_VERSION,
                maxDevices = 1,
                isBetaFullAccess = false
            )
        }

        val combinedError = extra.manualError ?: extra.repoStatus?.takeIf {
            it.contains("error", ignoreCase = true) ||
                it.contains("caduc", ignoreCase = true) ||
                it.contains("expir", ignoreCase = true) ||
                it.contains("tester", ignoreCase = true) ||
                it.contains("permiso", ignoreCase = true) ||
                it.contains("no está disponible", ignoreCase = true) ||
                it.contains("cerraste", ignoreCase = true) ||
                it.contains("bloquead", ignoreCase = true)
        }

        val buttonState = when {
            !isSignedIn -> CloudSyncButtonState.DISABLED_OFFLINE_ACCOUNT
            !isOnline -> CloudSyncButtonState.NO_INTERNET
            isSyncing || isRefreshing || extra.isProfileSyncing -> CloudSyncButtonState.SYNCING
            tokenExpired || !combinedError.isNullOrBlank() -> CloudSyncButtonState.ERROR
            queue.isNotEmpty() -> CloudSyncButtonState.PENDING
            else -> CloudSyncButtonState.SYNCED
        }

        val devicesWithCurrent = ensureCurrentDevicePresent(
            existing = local.devices,
            currentName = local.currentDeviceName,
            touchTimestamp = false
        )
        val envClientId = CloudPublicConfig.resolveGoogleClientId()
        val hasClientId = envClientId.isNotBlank() || auth.clientId.isNotBlank()

        CloudAccountUiState(
            hasCompletedWelcome = local.welcomeDone || isSignedIn,
            skippedWelcomeOffline = local.skipped && !isSignedIn,
            isSignedIn = isSignedIn,
            activeProvider = if (isSignedIn) CloudProviderId.GOOGLE_DRIVE else null,
            user = user,
            editableProfileName = resolvedName,
            entitlement = entitlement,
            currentDeviceId = _currentDeviceId,
            currentDeviceName = local.currentDeviceName,
            connectedDevices = devicesWithCurrent,
            isOnline = isOnline,
            pendingQueueCount = queue.size,
            lastSyncedAtMs = vaultSlice.lastSyncedAtMs,
            lastErrorMessage = if (tokenExpired) {
                "Tu sesión de prueba caducó (7 días). Inicia sesión de nuevo sin perder tus archivos locales."
            } else {
                combinedError
            },
            tokenExpiredNeedsRelogin = tokenExpired,
            syncButtonState = buttonState,
            hasConfiguredClientId = hasClientId,
            isAuthClientReady = extra.isAuthClientReady,
            isLaunchingSignIn = extra.isLaunchingSignIn,
            syncMode = auth.syncMode,
            favoriteBookKeys = vaultSlice.favoriteKeys
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = CloudAccountUiState(
            hasCompletedWelcome = prefs.getBoolean(KEY_WELCOME_DONE, false),
            skippedWelcomeOffline = prefs.getBoolean(KEY_SKIPPED_OFFLINE, false),
            currentDeviceId = _currentDeviceId,
            currentDeviceName = _currentDeviceName.value,
            connectedDevices = ensureCurrentDevicePresent(_devices.value, _currentDeviceName.value, touchTimestamp = false),
            lastSyncedAtMs = driveRepo.vault.getLastProfileSyncedAtMs(),
            hasConfiguredClientId = CloudPublicConfig.resolveGoogleClientId().isNotBlank() ||
                driveRepo.vault.getClientId().isNotBlank(),
            isAuthClientReady = false,
            isLaunchingSignIn = false,
            favoriteBookKeys = driveRepo.vault.getFavoriteBooksMap()
                .entries.filter { it.value.first }.map { it.key }.toSet()
        )
    )

    init {
        // Attach cross-device profile sync hooks onto DriveRepository without circular initialization
        driveRepo.onLocalBookImportedCallback = { docId ->
            profileSyncEngine.applySyncedBookStateToLocal(docId)
        }
        driveRepo.profileSyncCoordinator = { reason ->
            syncFullProfileInternal(
                reason = reason,
                uploadLargeFiles = (reason == "manual_sync" || reason == "oauth_login")
            )
        }

        // Seed public Client ID from BuildConfig (.env / Secrets) and ensure full Drive scopes
        scope.launch {
            val (envClientId, source) = CloudPublicConfig.resolveGoogleClientIdWithSource()
            if (envClientId.isNotBlank()) {
                Log.i(
                    TAG,
                    "Initialized OAuth client from $source: ${CloudPublicConfig.maskClientId(envClientId)} (redirectUri=${GoogleDriveAuthManager.REDIRECT_URI})"
                )
                driveRepo.saveClientConfigurationQuietly(
                    clientId = envClientId,
                    apiKey = driveRepo.vault.getApiKey(),
                    useMinimalScope = false
                )
            } else if (driveRepo.vault.getClientId().isBlank()) {
                Log.w(
                    TAG,
                    "Neither ANDROID_GOOGLE_CLIENT_ID nor VITE_GOOGLE_CLIENT_ID is configured in .env / Secrets. Google Sign-In will report unavailable."
                )
            } else {
                driveRepo.saveClientConfigurationQuietly(
                    clientId = driveRepo.vault.getClientId(),
                    apiKey = driveRepo.vault.getApiKey(),
                    useMinimalScope = false
                )
            }
            _isAuthClientReady.value = true
        }

        // React to OAuth sign-in state changes cleanly
        scope.launch {
            var wasSignedIn = driveRepo.authSnapshot.value.isSignedIn
            driveRepo.authSnapshot.collect { snap ->
                if (snap.isSignedIn) {
                    _awaitingOAuthCallback.set(false)
                    _isProcessingOAuthCallback.set(false)
                    _isLaunchingSignIn.value = false
                    _manualError.value = null
                    if (!_hasCompletedWelcome.value) {
                        markWelcomeCompleted(skippedOffline = false)
                    }
                    if (!wasSignedIn) {
                        Log.i(TAG, "Auth state transitioned to signed-in (${snap.accountEmail}). Triggering initial pull-first profile sync.")
                        if (!driveRepo.workspaceState.value.isProvisioned && driveRepo.isOnline.value) {
                            driveRepo.ensureLumaWorkspaceProvisioned(forceRefresh = false)
                        }
                        if (driveRepo.isOnline.value) {
                            syncFullProfileInternal(reason = "auth_connected", uploadLargeFiles = false)
                        }
                        startForegroundHeartbeat()
                    }
                } else {
                    stopForegroundHeartbeat()
                }
                wasSignedIn = snap.isSignedIn
            }
        }

        // Debounced auto-save (~2.5s) on any local edit to progress, bookmarks, highlights, books, notebooks, favorites, or themes
        scope.launch {
            LumaCloudSyncBus.mutations
                .debounce(2_500L)
                .collect { lastArea ->
                    if (driveRepo.authSnapshot.value.isSignedIn && driveRepo.isOnline.value) {
                        Log.d(SYNC_TAG, "Executing debounced auto-sync after local mutation ($lastArea)")
                        syncFullProfileInternal(
                            reason = "auto_debounce_$lastArea",
                            uploadLargeFiles = canAutoUploadLargeFiles()
                        )
                    }
                }
        }

        // Automatic catch-up sync when connectivity comes back online
        scope.launch {
            var wasOnline = driveRepo.isOnline.value
            driveRepo.isOnline
                .collect { online ->
                    if (!wasOnline && online && driveRepo.authSnapshot.value.isSignedIn) {
                        Log.i(SYNC_TAG, "Internet connection recovered; flushing luma-profile.json sync.")
                        syncFullProfileInternal(
                            reason = "network_recovered",
                            uploadLargeFiles = canAutoUploadLargeFiles()
                        )
                    }
                    wasOnline = online
                }
        }
    }

    /**
     * Called when app comes to foreground (`onResume`): refreshes `lastActive` and pulls remote
     * edits made on other devices (e.g. PC Windows), plus maintains a 3-minute active heartbeat.
     */
    fun onAppForeground() {
        if (!driveRepo.authSnapshot.value.isSignedIn) return
        startForegroundHeartbeat()
        if (driveRepo.isOnline.value) {
            scope.launch {
                syncFullProfileInternal(reason = "app_foreground", uploadLargeFiles = false)
            }
        }
    }

    /**
     * Called when app moves to background (`onStop`): stops the heartbeat timer and immediately
     * flushes any pending progress/note/theme changes to Drive while network is available.
     */
    fun onAppBackground() {
        stopForegroundHeartbeat()
        if (!driveRepo.authSnapshot.value.isSignedIn || !driveRepo.isOnline.value) return
        scope.launch {
            syncFullProfileInternal(reason = "app_background", uploadLargeFiles = false)
        }
    }

    private fun startForegroundHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(FOREGROUND_HEARTBEAT_INTERVAL_MS)
                if (driveRepo.authSnapshot.value.isSignedIn && driveRepo.isOnline.value) {
                    syncFullProfileInternal(reason = "heartbeat", uploadLargeFiles = false)
                }
            }
        }
    }

    private fun stopForegroundHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    /**
     * Records the user's decision to skip cloud sign-in on first launch and enter offline mode.
     * The welcome screen will never be forced again unless explicitly reset.
     */
    fun skipWelcomeUseOffline() {
        markWelcomeCompleted(skippedOffline = true)
    }

    fun markWelcomeCompleted(skippedOffline: Boolean) {
        prefs.edit()
            .putBoolean(KEY_WELCOME_DONE, true)
            .putBoolean(KEY_SKIPPED_OFFLINE, skippedOffline)
            .apply()
        _hasCompletedWelcome.value = true
        _skippedOffline.value = skippedOffline
    }

    fun updateProfileDisplayName(newName: String) {
        val clean = sanitizePlainText(newName, 60)
        if (clean.isBlank()) return
        prefs.edit()
            .putString(KEY_PROFILE_NAME, clean)
            .putLong(KEY_PROFILE_NAME_UPDATED_AT, System.currentTimeMillis())
            .apply()
        _customDisplayName.value = clean
        LumaCloudSyncBus.notifyLocalMutation("profile_name")
    }

    fun updateCurrentDeviceName(newName: String) {
        val clean = sanitizePlainText(newName, 50)
        if (clean.isBlank()) return
        prefs.edit()
            .putString(KEY_DEVICE_NAME, clean)
            .putBoolean(KEY_DEVICE_NAME_CUSTOMIZED, true)
            .apply()
        _currentDeviceName.value = clean
        val updated = ensureCurrentDevicePresent(_devices.value, clean, touchTimestamp = true)
        persistDevices(updated)
        LumaCloudSyncBus.notifyLocalMutation("device_name")
    }

    fun removeDevice(deviceId: String) {
        if (deviceId == _currentDeviceId) return
        Log.i(SYNC_TAG, "Removing device tombstone for deviceId=$deviceId")
        driveRepo.vault.recordRemovedDevice(deviceId)
        val filtered = _devices.value.filterNot { it.deviceId == deviceId }
        persistDevices(filtered)
        if (driveRepo.authSnapshot.value.isSignedIn && driveRepo.isOnline.value) {
            scope.launch {
                syncFullProfileInternal(reason = "remove_device", uploadLargeFiles = false)
            }
        }
    }

    fun toggleBookFavorite(title: String, format: String): Boolean {
        val key = LumaSyncedBook.buildSyncKey(title, format)
        val nextValue = !(driveRepo.vault.getFavoriteBooksMap()[key]?.first ?: false)
        driveRepo.vault.setBookFavorite(key, nextValue, System.currentTimeMillis())
        LumaCloudSyncBus.notifyLocalMutation("favorite_book")
        return nextValue
    }

    fun isBookFavorite(title: String, format: String): Boolean {
        val key = LumaSyncedBook.buildSyncKey(title, format)
        return driveRepo.vault.getFavoriteBooksMap()[key]?.first ?: false
    }

    fun toggleNotebookFavorite(title: String): Boolean {
        val key = "nb::${LumaSyncedNotebook.buildSyncKey(title)}"
        val nextValue = !(driveRepo.vault.getFavoriteBooksMap()[key]?.first ?: false)
        driveRepo.vault.setBookFavorite(key, nextValue, System.currentTimeMillis())
        LumaCloudSyncBus.notifyLocalMutation("favorite_notebook")
        return nextValue
    }

    /**
     * Direct Google Sign-In flow via Android Custom Tabs + PKCE (fallback to system browser ACTION_VIEW).
     * Always requests full Drive + appDataFolder scopes so `luma-profile.json` and `LUMA/` sync work seamlessly.
     */
    fun launchDirectGoogleSignIn(context: Context): Result<Unit> {
        if (!_isAuthClientReady.value) {
            return Result.failure(IllegalStateException("Google aún se está preparando. Espera un momento."))
        }

        val (envClientId, clientIdSource) = CloudPublicConfig.resolveGoogleClientIdWithSource()
        val effectiveClientId = if (envClientId.isNotBlank()) {
            driveRepo.saveClientConfigurationQuietly(
                clientId = envClientId,
                apiKey = driveRepo.vault.getApiKey(),
                useMinimalScope = false
            )
            envClientId
        } else {
            val cached = driveRepo.vault.getClientId()
            if (cached.isNotBlank()) {
                driveRepo.saveClientConfigurationQuietly(
                    clientId = cached,
                    apiKey = driveRepo.vault.getApiKey(),
                    useMinimalScope = false
                )
            }
            cached
        }

        if (effectiveClientId.isBlank()) {
            Log.e(
                TAG,
                "Google Sign-In unavailable: neither ANDROID_GOOGLE_CLIENT_ID nor VITE_GOOGLE_CLIENT_ID is configured in .env / BuildConfig."
            )
            val userMsg = "El inicio de sesión no está disponible en este momento"
            _manualError.value = userMsg
            recordError("Config", "ANDROID_GOOGLE_CLIENT_ID & VITE_GOOGLE_CLIENT_ID missing")
            return Result.failure(IllegalStateException(userMsg))
        }

        if (!uiState.value.isOnline) {
            val offlineMsg = "Sin conexión a internet. Conéctate e intenta de nuevo (puedes seguir usando Luma sin conexión)."
            _manualError.value = offlineMsg
            recordError("GoogleSignIn", offlineMsg)
            return Result.failure(IllegalStateException(offlineMsg))
        }

        _manualError.value = null
        _isLaunchingSignIn.value = true
        _isProcessingOAuthCallback.set(false)
        val intentResult = googleProvider.buildSignInIntent()
        val authViewIntent = intentResult.getOrElse { err ->
            _isLaunchingSignIn.value = false
            val friendly = mapFriendlyCloudError(err.message)
            _manualError.value = friendly
            recordError("GoogleSignIn", friendly)
            return Result.failure(IllegalStateException(friendly))
        }

        val authUri = authViewIntent.data
            ?: run {
                _isLaunchingSignIn.value = false
                val msg = "URL de autorización inválida para Google OAuth."
                _manualError.value = msg
                recordError("GoogleSignIn", msg)
                return Result.failure(IllegalStateException(msg))
            }

        val isActivityContext = context is Activity
        val pm = context.packageManager
        val probeIntent = Intent(Intent.ACTION_VIEW, authUri).addCategory(Intent.CATEGORY_BROWSABLE)
        val visibleBrowsers = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(probeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
        }.getOrDefault(emptyList())
        val customTabsPackage = runCatching {
            CustomTabsClient.getPackageName(context, emptyList())
        }.getOrNull()

        val maskedClient = CloudPublicConfig.maskClientId(effectiveClientId)
        val resolvedSource = if (envClientId.isNotBlank()) clientIdSource else "VAULT_CACHED"
        Log.i(
            TAG,
            "Launching Google OAuth: source=$resolvedSource, clientId=$maskedClient, redirectUri=${GoogleDriveAuthManager.REDIRECT_URI}, " +
                "customTabsPkg=$customTabsPackage, visibleBrowsers=$visibleBrowsers, isActivityContext=$isActivityContext"
        )

        // 1. Prefer Chrome Custom Tabs (keeps session inside app task & returns cleanly via singleTop redirect)
        if (!customTabsPackage.isNullOrBlank()) {
            val customTabsResult = runCatching {
                val ctIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                ctIntent.intent.setPackage(customTabsPackage)
                if (!isActivityContext) {
                    ctIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                _awaitingOAuthCallback.set(true)
                ctIntent.launchUrl(context, authUri)
            }
            if (customTabsResult.isSuccess) {
                Log.i(TAG, "Custom Tabs launched successfully via package=$customTabsPackage")
                return Result.success(Unit)
            } else {
                _awaitingOAuthCallback.set(false)
                Log.w(
                    TAG,
                    "Custom Tabs launch failed for pkg=$customTabsPackage; falling back to ACTION_VIEW.",
                    customTabsResult.exceptionOrNull()
                )
            }
        }

        // 2. Targeted ACTION_VIEW browser intent (when PackageManager exposed a browser package)
        if (visibleBrowsers.isNotEmpty()) {
            val targetedResult = runCatching {
                val browserIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    setPackage(visibleBrowsers.first())
                    if (!isActivityContext) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                _awaitingOAuthCallback.set(true)
                context.startActivity(browserIntent)
            }
            if (targetedResult.isSuccess) {
                Log.i(TAG, "Targeted ACTION_VIEW launched via pkg=${visibleBrowsers.first()}")
                return Result.success(Unit)
            } else {
                _awaitingOAuthCallback.set(false)
                Log.w(
                    TAG,
                    "Targeted ACTION_VIEW failed for pkg=${visibleBrowsers.first()}; trying untargeted ACTION_VIEW.",
                    targetedResult.exceptionOrNull()
                )
            }
        }

        // 3. Untargeted ACTION_VIEW fallback (lets Android system resolver pick browser even on restricted visibility)
        return runCatching {
            val genericBrowserIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (!isActivityContext) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            _awaitingOAuthCallback.set(true)
            context.startActivity(genericBrowserIntent)
            Log.i(TAG, "Untargeted ACTION_VIEW fallback launched successfully.")
            Unit
        }.onFailure { err ->
            _awaitingOAuthCallback.set(false)
            _isLaunchingSignIn.value = false
            val diag = "cause=${err.javaClass.simpleName}(${err.message}), intent=ACTION_VIEW/https, " +
                "redirectUri=${GoogleDriveAuthManager.REDIRECT_URI}, clientId=$maskedClient ($resolvedSource), " +
                "customTabsPkg=$customTabsPackage, visibleBrowsers=$visibleBrowsers"
            Log.e(TAG, "Google OAuth browser launch failed: $diag", err)
            val userMsg = if (err is ActivityNotFoundException) {
                "No se encontró un navegador compatible para abrir Google OAuth (revisa Chrome/navegador predeterminado)."
            } else {
                "No se pudo abrir la ventana de Google (${err.javaClass.simpleName})."
            }
            _manualError.value = userMsg
            recordError("GoogleSignIn", "$userMsg [$diag]")
        }
    }

    /**
     * Marks synchronously (before IO token exchange starts) that MainActivity received an OAuth
     * callback URI so [onHostActivityResumed] never aborts slow mobile token exchanges as cancelled.
     */
    fun onOAuthRedirectStarted() {
        Log.d(TAG, "OAuth redirect received; pausing cancel-detection while exchanging code for tokens.")
        _isProcessingOAuthCallback.set(true)
        _awaitingOAuthCallback.set(false)
        _isLaunchingSignIn.value = true
    }

    /**
     * Called when host Activity resumes so closing the Google OAuth window without completing login
     * resets the loading state and surfaces a clear message.
     */
    fun onHostActivityResumed() {
        if (!_awaitingOAuthCallback.get() || _isProcessingOAuthCallback.get()) return
        scope.launch {
            delay(1_100L)
            if (_isProcessingOAuthCallback.get()) return@launch
            if (_awaitingOAuthCallback.compareAndSet(true, false) && !driveRepo.authSnapshot.value.isSignedIn) {
                _isLaunchingSignIn.value = false
                if (_manualError.value.isNullOrBlank()) {
                    _manualError.value = "Cerraste la ventana de inicio de sesión antes de terminar."
                }
            }
        }
    }

    fun onOAuthCallbackHandled() {
        _isProcessingOAuthCallback.set(false)
        _awaitingOAuthCallback.set(false)
        _isLaunchingSignIn.value = false
    }

    suspend fun connectWithManualTokenOrRedirect(rawInput: String): Result<String> {
        val result = driveRepo.connectManualTokenOrRedirect(rawInput)
        result.onSuccess {
            _manualError.value = null
            markWelcomeCompleted(skippedOffline = false)
            if (driveRepo.isOnline.value) {
                syncFullProfileInternal(reason = "manual_oauth_login", uploadLargeFiles = false)
            }
        }.onFailure { err ->
            val friendly = mapFriendlyCloudError(err.message)
            _manualError.value = friendly
            recordError("ManualSignIn", friendly)
        }
        return result
    }

    /**
     * Signs out cleanly and returns the app to 100% offline mode WITHOUT deleting local books/notebooks.
     */
    suspend fun signOutKeepLocalFiles() {
        stopForegroundHeartbeat()
        driveRepo.signOut()
        _manualError.value = null
        prefs.edit().putBoolean(KEY_SKIPPED_OFFLINE, true).apply()
        _skippedOffline.value = true
    }

    /**
     * Revokes access, signs out, and removes local cloud profile/device cache metadata (keeps user's own Drive files).
     */
    suspend fun disconnectAndClearLocalCloudData() {
        stopForegroundHeartbeat()
        driveRepo.signOut()
        driveRepo.clearLocalWorkspaceStateKeepFiles()
        _manualError.value = null
        _customDisplayName.value = ""
        prefs.edit()
            .remove(KEY_PROFILE_NAME)
            .remove(KEY_PROFILE_NAME_UPDATED_AT)
            .remove(KEY_DEVICES_JSON)
            .putBoolean(KEY_SKIPPED_OFFLINE, true)
            .apply()
        _skippedOffline.value = true
        _devices.value = ensureCurrentDevicePresent(emptyList(), _currentDeviceName.value, touchTimestamp = true)
        driveRepo.clearStatusMessage()
    }

    suspend fun triggerSyncNow() {
        if (!uiState.value.isSignedIn) return
        _manualError.value = null
        driveRepo.syncAllNow()
    }

    private suspend fun syncFullProfileInternal(
        reason: String,
        uploadLargeFiles: Boolean
    ) {
        if (!driveRepo.authSnapshot.value.isSignedIn) return
        if (!driveRepo.isOnline.value) {
            Log.d(SYNC_TAG, "[$reason] Skipping sync while offline.")
            return
        }
        _isProfileSyncing.value = true
        try {
            val snap = driveRepo.authSnapshot.value
            val currentName = _currentDeviceName.value
            val (_, detectedPlatform) = detectDeviceNameAndPlatform()
            val currentDev = CloudDeviceInfo(
                deviceId = _currentDeviceId,
                deviceName = currentName,
                platform = detectedPlatform,
                lastActiveAtMs = System.currentTimeMillis(),
                isCurrentDevice = true,
                appVersion = CloudPublicConfig.APP_BETA_VERSION
            )
            val cachedDevs = ensureCurrentDevicePresent(_devices.value, currentName, touchTimestamp = true)
            val email = snap.accountEmail
            val fallbackName = email.substringBefore('@')
                .replace('.', ' ')
                .replaceFirstChar { it.uppercase() }
                .ifBlank { "Usuario Luma" }
            val effectiveDisplayName = _customDisplayName.value.ifBlank { fallbackName }
            val displayNameTs = prefs.getLong(KEY_PROFILE_NAME_UPDATED_AT, 0L)

            val result = profileSyncEngine.pullFirstThenMergeAndPush(
                userId = "google:${email.lowercase().ifBlank { _currentDeviceId }}",
                displayName = effectiveDisplayName,
                displayNameUpdatedAtMs = displayNameTs,
                defaultProvider = CloudProviderId.GOOGLE_DRIVE.name,
                defaultProviderUpdatedAtMs = 0L,
                autoSaveEnabled = snap.syncMode != DriveSyncMode.MANUAL,
                autoSaveUpdatedAtMs = 0L,
                currentDevice = currentDev,
                cachedDevices = cachedDevs,
                reason = reason,
                uploadLargeFiles = uploadLargeFiles,
                touchLastActive = true
            )

            result.onSuccess { outcome ->
                persistDevices(outcome.mergedProfile.devices)
                if (outcome.mergedProfile.displayName.isNotBlank() &&
                    outcome.mergedProfile.displayNameUpdatedAtMs > displayNameTs
                ) {
                    prefs.edit()
                        .putString(KEY_PROFILE_NAME, outcome.mergedProfile.displayName)
                        .putLong(KEY_PROFILE_NAME_UPDATED_AT, outcome.mergedProfile.displayNameUpdatedAtMs)
                        .apply()
                    _customDisplayName.value = outcome.mergedProfile.displayName
                }
                if (reason == "manual_sync") {
                    _manualError.value = null
                }
                Log.i(
                    SYNC_TAG,
                    "[$reason] Profile sync OK: devices=${outcome.mergedProfile.devices.size}/${CloudPublicConfig.MAX_SYNC_DEVICES}, uploadedFiles=${outcome.uploadedFilesCount}"
                )
            }.onFailure { err ->
                val raw = (err as? DriveApiException)?.userMessage ?: err.message
                val friendly = mapFriendlyCloudError(raw)
                Log.e(SYNC_TAG, "[$reason] Profile sync failed: $friendly", err)
                recordError("ProfileSync:$reason", friendly)
                if (reason == "manual_sync" || (err as? DriveApiException)?.isAuthError == true) {
                    _manualError.value = friendly
                }
            }
        } finally {
            _isProfileSyncing.value = false
        }
    }

    private fun canAutoUploadLargeFiles(): Boolean = when (driveRepo.vault.getSyncMode()) {
        DriveSyncMode.MANUAL -> false
        DriveSyncMode.WIFI_ONLY -> driveRepo.isOnWifi.value
        DriveSyncMode.ALWAYS -> true
    }

    fun clearManualError() {
        _manualError.value = null
        driveRepo.clearStatusMessage()
    }

    fun recordError(area: String, message: String) {
        val entry = CloudErrorLogEntry(
            timestampMs = System.currentTimeMillis(),
            area = sanitizePlainText(area, 32),
            message = sanitizePlainText(message, 240)
        )
        _errorLogs.value = (_errorLogs.value + entry).takeLast(40)
    }

    fun exportErrorLogsText(): String {
        val logs = _errorLogs.value
        if (logs.isEmpty()) {
            return "Luma ${CloudPublicConfig.APP_BETA_VERSION} · Sin errores registrados en esta sesión."
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return buildString {
            appendLine("Luma ${CloudPublicConfig.APP_BETA_VERSION} · Dispositivo: ${_currentDeviceName.value}")
            logs.forEach { e ->
                appendLine("[${fmt.format(Date(e.timestampMs))}] (${e.area}) ${e.message}")
            }
        }
    }

    suspend fun resolveCurrentEntitlement(): EntitlementSnapshot =
        entitlementService.resolveEntitlement(uiState.value.user)

    fun mapFriendlyCloudError(raw: String?): String {
        val lower = raw.orEmpty().lowercase()
        return when {
            lower.contains("no está disponible en este momento") ->
                "El inicio de sesión no está disponible en este momento"
            lower.contains("redirect_uri_mismatch") || lower.contains("custom uri") ->
                "El Client ID OAuth no acepta el redirect móvil (${GoogleDriveAuthManager.REDIRECT_URI}). Usa un cliente OAuth tipo Android con Custom URI scheme habilitado."
            lower.contains("popup_blocked") || lower.contains("bloquead") || lower.contains("activitynotfound") ->
                "La ventana de Google fue bloqueada o no hay un navegador compatible disponible."
            lower.contains("popup_closed") || lower.contains("user_cancelled") || lower.contains("cerraste la ventana") ->
                "Cerraste la ventana de inicio de sesión antes de terminar."
            lower.contains("access_denied") || lower.contains("org_internal") || lower.contains("tester") || lower.contains("unverified") ->
                "Tu correo no está autorizado en modo pruebas. Pide acceso al desarrollador."
            lower.contains("invalid_grant") || (lower.contains("token") && lower.contains("expir")) ->
                "Tu sesión caducó. Inicia sesión de nuevo; tus archivos locales y cambios pendientes siguen a salvo."
            lower.contains("storagequotaexceeded") || lower.contains("quota") ->
                "Sin espacio suficiente en tu Google Drive."
            lower.contains("client id") || lower.contains("vite_google_client_id") -> {
                Log.e(TAG, "Missing client id configuration: $raw")
                "El inicio de sesión no está disponible en este momento"
            }
            lower.contains("unable to resolve host") || lower.contains("sin internet") || lower.contains("sin conexión") ->
                "Sin conexión a internet. Conéctate e intenta de nuevo (puedes seguir usando Luma sin conexión)."
            else -> raw?.takeIf { it.isNotBlank() } ?: "No se pudo completar la operación en la nube."
        }
    }

    private fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "luma-${UUID.randomUUID().toString().take(12)}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    private fun getOrCreateDeviceName(): String {
        val existing = prefs.getString(KEY_DEVICE_NAME, null)
        val customized = prefs.getBoolean(KEY_DEVICE_NAME_CUSTOMIZED, false)
        if (!existing.isNullOrBlank() && customized) {
            return existing
        }
        val (detected, _) = detectDeviceNameAndPlatform(
            model = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty()
        )
        if (existing.isNullOrBlank() || existing != detected) {
            prefs.edit().putString(KEY_DEVICE_NAME, detected).apply()
        }
        return detected
    }

    private fun loadStoredDevices(): List<CloudDeviceInfo> {
        val raw = prefs.getString(KEY_DEVICES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length().coerceAtMost(CloudPublicConfig.MAX_SYNC_DEVICES)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = sanitizePlainText(o.optString("id").ifBlank { o.optString("deviceId") }, 80)
                    if (id.isNotBlank()) {
                        val name = sanitizePlainText(o.optString("name").ifBlank { o.optString("deviceName", "Dispositivo") }, 60)
                        val activeMs = parseIsoOrEpochTimestamp(o.opt("lastActiveAtMs"))
                            .takeIf { it > 0L }
                            ?: parseIsoOrEpochTimestamp(o.opt("lastActive"))
                            .takeIf { it > 0L }
                            ?: System.currentTimeMillis()
                        add(
                            CloudDeviceInfo(
                                deviceId = id,
                                deviceName = name,
                                platform = sanitizePlainText(o.optString("platform", "Android"), 24),
                                lastActiveAtMs = activeMs,
                                isCurrentDevice = id == _currentDeviceId,
                                appVersion = sanitizePlainText(
                                    o.optString("appVersion", CloudPublicConfig.APP_BETA_VERSION),
                                    32
                                )
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun ensureCurrentDevicePresent(
        existing: List<CloudDeviceInfo>,
        currentName: String,
        touchTimestamp: Boolean
    ): List<CloudDeviceInfo> {
        val removed = driveRepo.vault.getRemovedDevices()
        val prevCurrent = existing.firstOrNull { it.deviceId == _currentDeviceId }
        val others = existing.filter { dev ->
            if (dev.deviceId == _currentDeviceId) return@filter false
            val removedAt = removed[dev.deviceId] ?: 0L
            removedAt == 0L || dev.lastActiveAtMs > removedAt
        }.map { it.copy(isCurrentDevice = false) }
        val (_, platform) = detectDeviceNameAndPlatform()
        val current = CloudDeviceInfo(
            deviceId = _currentDeviceId,
            deviceName = currentName,
            platform = platform,
            lastActiveAtMs = if (touchTimestamp || prevCurrent == null) System.currentTimeMillis() else prevCurrent.lastActiveAtMs,
            isCurrentDevice = true,
            appVersion = CloudPublicConfig.APP_BETA_VERSION
        )
        return (listOf(current) + others)
            .sortedByDescending { it.lastActiveAtMs }
            .take(CloudPublicConfig.MAX_SYNC_DEVICES)
    }

    private fun persistDevices(list: List<CloudDeviceInfo>) {
        val normalized = list
            .map { dev -> dev.copy(isCurrentDevice = dev.deviceId == _currentDeviceId) }
            .take(CloudPublicConfig.MAX_SYNC_DEVICES)
        val arr = JSONArray()
        normalized.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.deviceId)
                put("name", d.deviceName)
                put("appVersion", d.appVersion)
                put("lastActive", formatIsoTimestamp(d.lastActiveAtMs))
                put("deviceId", d.deviceId)
                put("deviceName", d.deviceName)
                put("platform", d.platform)
                put("lastActiveAtMs", d.lastActiveAtMs)
            })
        }
        prefs.edit().putString(KEY_DEVICES_JSON, arr.toString()).apply()
        _devices.value = normalized
    }

    private data class LocalProfileSlice(
        val welcomeDone: Boolean,
        val skipped: Boolean,
        val customDisplayName: String,
        val currentDeviceName: String,
        val devices: List<CloudDeviceInfo>
    )

    private data class AuthUiExtraSlice(
        val repoStatus: String?,
        val manualError: String?,
        val isAuthClientReady: Boolean,
        val isLaunchingSignIn: Boolean,
        val isProfileSyncing: Boolean
    )

    private data class VaultSyncSlice(
        val lastSyncedAtMs: Long,
        val favoriteKeys: Set<String>
    )

    companion object {
        private const val TAG = "LumaCloudAuth"
        private const val SYNC_TAG = "LumaCloudSync"
        private const val FOREGROUND_HEARTBEAT_INTERVAL_MS = 180_000L
        private const val PREFS_NAME = "luma_cloud_account_v1"
        private const val KEY_WELCOME_DONE = "welcome_completed"
        private const val KEY_SKIPPED_OFFLINE = "welcome_skipped_offline"
        private const val KEY_PROFILE_NAME = "cloud_profile_display_name"
        private const val KEY_PROFILE_NAME_UPDATED_AT = "cloud_profile_name_updated_at"
        private const val KEY_DEVICE_ID = "cloud_device_id"
        private const val KEY_DEVICE_NAME = "cloud_device_name"
        private const val KEY_DEVICE_NAME_CUSTOMIZED = "cloud_device_name_customized"
        private const val KEY_DEVICES_JSON = "cloud_devices_json"

        @Volatile
        private var INSTANCE: CloudAccountManager? = null

        fun getInstance(context: Context): CloudAccountManager {
            return INSTANCE ?: synchronized(this) {
                val appCtx = context.applicationContext
                INSTANCE ?: CloudAccountManager(
                    appContext = appCtx,
                    driveRepo = DriveRepository.getInstance(appCtx)
                ).also { INSTANCE = it }
            }
        }
    }
}
