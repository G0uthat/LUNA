package com.example.drive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.cloud.CloudAccountManager
import com.example.core.cloud.CloudSyncButtonState
import com.example.core.cloud.CloudSyncStatusButton
import com.example.core.cloud.ConnectedDevicesCard
import com.example.core.cloud.formatRelativeSyncTime
import com.example.core.cloud.rememberSyncClockTickMs
import com.example.ui.components.LumaDropdownHeader
import com.example.ui.components.LumaFloatingDropdownDialog
import com.example.ui.components.TactileButton
import com.example.ui.theme.LocalFolioPalette
import kotlinx.coroutines.launch

private val CardShape18 = RoundedCornerShape(18.dp)
private val ChipShape12 = RoundedCornerShape(12.dp)

/**
 * Full "Ajustes → Fuentes" Google Drive BYOC configuration panel.
 * Manages the unified automatic `LUMA/` workspace (`Libros/`, `Cuadernos/`, `series.json`, `config.json`)
 * directly in the user's Google Drive, plus read-only migration for any previously added folder sources.
 */
@Composable
fun DriveSourcesSettingsContent(
    driveRepo: DriveRepository
) {
    val palette = LocalFolioPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val auth by driveRepo.authSnapshot.collectAsStateWithLifecycle()
    val workspace by driveRepo.workspaceState.collectAsStateWithLifecycle()
    val sources by driveRepo.sources.collectAsStateWithLifecycle(initialValue = emptyList())
    val allDriveFiles by driveRepo.allFiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val statusMsg by driveRepo.statusMessage.collectAsStateWithLifecycle()
    val isOnline by driveRepo.isOnline.collectAsStateWithLifecycle()
    val cloudAccountManager = remember(context) { CloudAccountManager.getInstance(context) }
    val cloudState by cloudAccountManager.uiState.collectAsStateWithLifecycle()

    var showPrivacyDialog by remember { mutableStateOf(false) }
    var authFeedback by remember { mutableStateOf<String?>(null) }
    var migrationTargetSource by remember { mutableStateOf<DriveSourceEntity?>(null) }
    var isMigratingSource by remember { mutableStateOf(false) }
    var deviceNameDraft by remember(cloudState.currentDeviceName) {
        mutableStateOf(cloudState.currentDeviceName)
    }
    val clockNowMs = rememberSyncClockTickMs(enabled = auth.isSignedIn)
    val relativeSyncText = remember(cloudState.lastSyncedAtMs, clockNowMs) {
        formatRelativeSyncTime(cloudState.lastSyncedAtMs, clockNowMs)
    }

    val legacySources = remember(sources, workspace) {
        sources.filter { !workspace.isManagedWorkspaceFolder(it.folderId) }
    }
    val librosFileCount = remember(allDriveFiles, workspace.librosFolderId) {
        if (workspace.librosFolderId.isBlank()) 0
        else allDriveFiles.count { it.parentFolderId == workspace.librosFolderId && !it.isFolder }
    }
    val cuadernosFileCount = remember(allDriveFiles, workspace.cuadernosFolderId) {
        if (workspace.cuadernosFolderId.isBlank()) 0
        else allDriveFiles.count { it.parentFolderId == workspace.cuadernosFolderId && !it.isFolder }
    }

    if (showPrivacyDialog) {
        DrivePrivacyDialog(onDismiss = { showPrivacyDialog = false })
    }

    migrationTargetSource?.let { legacySrc ->
        LegacyMigrationDialog(
            source = legacySrc,
            isMigrating = isMigratingSource,
            onMoveToLuma = {
                if (!isMigratingSource) {
                    isMigratingSource = true
                    scope.launch {
                        val res = driveRepo.migrateLegacySourceToLumaWorkspace(
                            legacySource = legacySrc,
                            moveFiles = true,
                            unlinkSourceAfter = false
                        )
                        isMigratingSource = false
                        migrationTargetSource = null
                        res.onSuccess { count ->
                            Toast.makeText(context, "$count archivo(s) movidos a LUMA/", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                context,
                                (err as? DriveApiException)?.userMessage ?: err.localizedMessage ?: "Error al migrar",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            onCopyToLuma = {
                if (!isMigratingSource) {
                    isMigratingSource = true
                    scope.launch {
                        val res = driveRepo.migrateLegacySourceToLumaWorkspace(
                            legacySource = legacySrc,
                            moveFiles = false,
                            unlinkSourceAfter = false
                        )
                        isMigratingSource = false
                        migrationTargetSource = null
                        res.onSuccess { count ->
                            Toast.makeText(context, "$count archivo(s) copiados a LUMA/", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                context,
                                (err as? DriveApiException)?.userMessage ?: err.localizedMessage ?: "Error al copiar",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            onDismiss = {
                if (!isMigratingSource) migrationTargetSource = null
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 12.dp)
            .testTag("drive_sources_settings_root"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Connection & Status Hero Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CardShape18)
                .background(palette.surfaceAlt.copy(alpha = 0.65f))
                .border(1.dp, palette.border, CardShape18)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (auth.isSignedIn) Color(0x2216A34A) else palette.accentSoft
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (auth.isSignedIn) Icons.Rounded.CloudDone else Icons.Rounded.CloudQueue,
                        contentDescription = null,
                        tint = if (auth.isSignedIn) Color(0xFF16A34A) else palette.accent,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (auth.isSignedIn) "Google Drive conectado" else "Tu propio Google Drive",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = palette.ink
                    )
                    Text(
                        text = if (auth.isSignedIn) {
                            auth.accountEmail.ifBlank { "Sesión activa · cifrada localmente" }
                        } else {
                            "Conexión directa a Drive API v3 sin servidores externos"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (isOnline) Color(0x2016A34A) else Color(0x20E11D48))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (isOnline) "En línea" else "Offline",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (isOnline) Color(0xFF16A34A) else Color(0xFFE11D48)
                    )
                }
            }

            val displayedAuthBanner = authFeedback ?: cloudState.lastErrorMessage ?: statusMsg
            if (!displayedAuthBanner.isNullOrBlank()) {
                Text(
                    text = displayedAuthBanner,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChipShape12)
                        .background(palette.accentSoft)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (auth.isSignedIn) {
                    OutlinedButton(
                        onClick = { scope.launch { cloudAccountManager.signOutKeepLocalFiles() } },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("drive_sign_out_btn")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Logout,
                            contentDescription = null,
                            tint = Color(0xFFE11D48),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("Desconectar", color = Color(0xFFE11D48))
                    }
                } else {
                    TactileButton(
                        onClick = {
                            authFeedback = null
                            cloudAccountManager.launchDirectGoogleSignIn(context).onFailure { err ->
                                authFeedback = err.message ?: "El inicio de sesión no está disponible en este momento"
                            }
                        },
                        enabled = cloudState.isAuthClientReady && !cloudState.isLaunchingSignIn,
                        cornerRadius = 14.dp,
                        lipDepth = 2.dp,
                        modifier = Modifier
                            .weight(1.25f)
                            .testTag("drive_sign_in_btn")
                    ) {
                        if (!cloudState.isAuthClientReady || cloudState.isLaunchingSignIn) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = palette.onAccent
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (!cloudState.isAuthClientReady) "Preparando…" else "Abriendo…",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        } else {
                            Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Conectar Google", fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }

                OutlinedButton(
                    onClick = { showPrivacyDialog = true },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("drive_privacy_button")
                ) {
                    Icon(Icons.Rounded.Shield, contentDescription = "Privacidad", modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Privacidad")
                }
            }

            if (!auth.isSignedIn) {
                Text(
                    text = "Luma usa tu Google Drive para guardar y sincronizar tus archivos. No usamos servidores propios.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted
                )
            }
        }

        // 2. Unified Automatic "LUMA en tu Drive" Workspace Card
        val workspaceStatusLabel = when {
            workspace.isProvisioning -> "Configurando…"
            !auth.isSignedIn -> "Pendiente de conexión"
            !workspace.lastError.isNullOrBlank() -> "Error"
            workspace.isProvisioned -> "Listo"
            else -> "Pendiente"
        }
        val workspaceStatusBg = when {
            workspace.isProvisioning -> palette.accentSoft
            !auth.isSignedIn -> palette.surface
            !workspace.lastError.isNullOrBlank() -> Color(0x20E11D48)
            workspace.isProvisioned -> Color(0x2016A34A)
            else -> palette.surface
        }
        val workspaceStatusTint = when {
            workspace.isProvisioning -> palette.accent
            !auth.isSignedIn -> palette.inkMuted
            !workspace.lastError.isNullOrBlank() -> Color(0xFFE11D48)
            workspace.isProvisioned -> Color(0xFF16A34A)
            else -> palette.inkMuted
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CardShape18)
                .background(palette.surfaceAlt.copy(alpha = 0.65f))
                .border(1.dp, palette.border, CardShape18)
                .padding(14.dp)
                .testTag("drive_luma_workspace_card"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.accentSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Folder, contentDescription = null, tint = palette.accent, modifier = Modifier.size(22.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LUMA en tu Drive",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = palette.ink
                    )
                    Text(
                        text = "Estructura única y automática compartida entre todos tus dispositivos",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(workspaceStatusBg)
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                        .testTag("drive_workspace_status_badge")
                ) {
                    Text(
                        text = workspaceStatusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = workspaceStatusTint
                    )
                }
            }

            if (!workspace.lastError.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChipShape12)
                        .background(Color(0x16E11D48))
                        .border(1.dp, Color(0x44E11D48), ChipShape12)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = workspace.lastError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFE11D48),
                        fontWeight = FontWeight.SemiBold
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch { driveRepo.ensureLumaWorkspaceProvisioned(forceRefresh = true) }
                        },
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .testTag("drive_workspace_retry_btn")
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Reintentar configuración")
                    }
                }
            }

            // Hierarchy preview of LUMA/ workspace
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ChipShape12)
                    .background(palette.surface)
                    .border(1.dp, palette.border, ChipShape12)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WorkspaceStructureRow(
                    icon = Icons.Rounded.Folder,
                    tint = palette.accent,
                    pathLabel = "LUMA/",
                    subtitle = "Carpeta raíz automática en Mi unidad",
                    ready = workspace.rootFolderId.isNotBlank()
                )
                WorkspaceStructureRow(
                    icon = Icons.Rounded.AutoStories,
                    tint = Color(0xFF2563EB),
                    pathLabel = "   ├── Libros/",
                    subtitle = if (workspace.librosFolderId.isNotBlank()) {
                        "$librosFileCount libro(s) · sube aquí tus EPUB o PDF desde cualquier PC"
                    } else {
                        "Carpeta automática para tus libros"
                    },
                    ready = workspace.librosFolderId.isNotBlank()
                )
                WorkspaceStructureRow(
                    icon = Icons.Rounded.Draw,
                    tint = Color(0xFF7C3AED),
                    pathLabel = "   ├── Cuadernos/",
                    subtitle = if (workspace.cuadernosFolderId.isNotBlank()) {
                        "$cuadernosFileCount cuaderno(s) .luma sincronizados"
                    } else {
                        "Carpeta automática para tus cuadernos .luma"
                    },
                    ready = workspace.cuadernosFolderId.isNotBlank()
                )
                WorkspaceStructureRow(
                    icon = Icons.Rounded.Description,
                    tint = Color(0xFF0D9488),
                    pathLabel = "   ├── series.json",
                    subtitle = "Colecciones y series compartidas",
                    ready = workspace.seriesFileId.isNotBlank()
                )
                WorkspaceStructureRow(
                    icon = Icons.Rounded.Tune,
                    tint = Color(0xFFD97706),
                    pathLabel = "   └── config.json",
                    subtitle = "Preferencias de lectura y sincronización",
                    ready = workspace.configFileId.isNotBlank()
                )
            }

            if (auth.isSignedIn) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(workspace.rootWebUrl))
                            runCatching { context.startActivity(intent) }.onFailure {
                                Toast.makeText(context, "No se pudo abrir Google Drive", Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = workspace.rootFolderId.isNotBlank(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("drive_open_in_drive_btn")
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Abrir en Drive", maxLines = 1)
                    }

                    TactileButton(
                        onClick = {
                            scope.launch {
                                authFeedback = null
                                cloudAccountManager.triggerSyncNow()
                            }
                        },
                        enabled = cloudState.syncButtonState != CloudSyncButtonState.SYNCING && !workspace.isProvisioning,
                        cornerRadius = 14.dp,
                        lipDepth = 2.dp,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("drive_settings_sync_now_btn")
                    ) {
                        if (cloudState.syncButtonState == CloudSyncButtonState.SYNCING || workspace.isProvisioning) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.onAccent)
                            Spacer(Modifier.width(6.dp))
                            Text("Sincronizando…", fontWeight = FontWeight.Bold, maxLines = 1)
                        } else {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Sincronizar ahora", fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }
        }

        // 3. Auto-Sync Mode Card (Manual / Solo con Wi-Fi / Siempre)
        val syncControlsEnabled = auth.isSignedIn
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CardShape18)
                .background(palette.surfaceAlt.copy(alpha = 0.65f))
                .border(1.dp, palette.border, CardShape18)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CloudSyncStatusButton(
                    accountManager = cloudAccountManager,
                    onOpenMyAccount = {},
                    onSyncClicked = if (syncControlsEnabled) {
                        {
                            scope.launch {
                                authFeedback = null
                                cloudAccountManager.triggerSyncNow()
                            }
                        }
                    } else null,
                    compact = false,
                    testTag = "drive_settings_sync_status_button"
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sincronización automática",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink
                    )
                    Text(
                        text = when (cloudState.syncButtonState) {
                            CloudSyncButtonState.DISABLED_OFFLINE_ACCOUNT -> "Requiere iniciar sesión"
                            CloudSyncButtonState.SYNCING -> "Sincronizando con Google Drive…"
                            CloudSyncButtonState.PENDING -> "Cambios pendientes de respaldo"
                            CloudSyncButtonState.NO_INTERNET -> "Sin internet · En cola local"
                            CloudSyncButtonState.ERROR -> "Error al sincronizar"
                            CloudSyncButtonState.SYNCED -> relativeSyncText
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (cloudState.syncButtonState == CloudSyncButtonState.ERROR) Color(0xFFE11D48) else palette.inkMuted
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (syncControlsEnabled) 1f else 0.55f),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (mode in DriveSyncMode.entries) {
                    val selected = auth.syncMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(ChipShape12)
                            .background(if (selected && syncControlsEnabled) palette.accent else palette.surface)
                            .border(
                                width = if (selected && syncControlsEnabled) 0.dp else 1.dp,
                                color = if (selected && syncControlsEnabled) palette.accent else palette.border,
                                shape = ChipShape12
                            )
                            .clickable(enabled = syncControlsEnabled) { driveRepo.setSyncMode(mode) }
                            .padding(horizontal = 6.dp, vertical = 8.dp)
                            .testTag("drive_sync_mode_${mode.name}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (selected && syncControlsEnabled) palette.onAccent else palette.ink,
                            maxLines = 1
                        )
                    }
                }
            }
            Text(
                text = if (syncControlsEnabled) {
                    auth.syncMode.subtitle
                } else {
                    "Inicia sesión con Google para activar la sincronización automática entre tus dispositivos."
                },
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted
            )
            if (syncControlsEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TactileButton(
                        onClick = {
                            scope.launch {
                                authFeedback = null
                                cloudAccountManager.triggerSyncNow()
                            }
                        },
                        enabled = cloudState.syncButtonState != CloudSyncButtonState.SYNCING && !workspace.isProvisioning,
                        cornerRadius = 12.dp,
                        lipDepth = 2.dp,
                        modifier = Modifier
                            .weight(1.2f)
                            .heightIn(min = 48.dp)
                            .testTag("drive_sync_now_card_btn")
                    ) {
                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = if (cloudState.syncButtonState == CloudSyncButtonState.SYNCING) "Sincronizando…" else "Sincronizar ahora",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(
                                ClipData.newPlainText("Luma Sync Logs", cloudAccountManager.exportErrorLogsText())
                            )
                            Toast.makeText(context, "Logs de sincronización copiados", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(0.9f)
                            .heightIn(min = 48.dp)
                            .testTag("drive_copy_logs_btn")
                    ) {
                        Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Logs", maxLines = 1)
                    }
                }
            }
        }

        // 3b. Connected Devices (up to 5: PC + Android mobile, etc.)
        if (auth.isSignedIn) {
            ConnectedDevicesCard(
                devices = cloudState.connectedDevices,
                currentDeviceNameDraft = deviceNameDraft,
                onDeviceNameDraftChange = { deviceNameDraft = it },
                onSaveCurrentDeviceName = {
                    cloudAccountManager.updateCurrentDeviceName(deviceNameDraft)
                    Toast.makeText(context, "Nombre de dispositivo guardado", Toast.LENGTH_SHORT).show()
                },
                onRemoveDevice = { devId -> cloudAccountManager.removeDevice(devId) },
                testTagPrefix = "drive_settings"
            )
        }

        // 4. Legacy Read-Only Additional Sources (only shown if user previously connected custom folders)
        if (legacySources.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CardShape18)
                    .background(palette.surfaceAlt.copy(alpha = 0.65f))
                    .border(1.dp, palette.border, CardShape18)
                    .padding(14.dp)
                    .testTag("drive_legacy_sources_card"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color(0xFFD97706), modifier = Modifier.size(18.dp))
                    Text(
                        text = "Fuentes anteriores (solo lectura) · ${legacySources.size}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink
                    )
                }
                Text(
                    text = "Estas carpetas ya existían antes del espacio automático LUMA/. Se conservan intactas en modo solo lectura; puedes migrar su contenido a LUMA/ cuando quieras.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted
                )

                for (src in legacySources) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ChipShape12)
                            .background(palette.surface)
                            .border(1.dp, palette.border, ChipShape12)
                            .padding(10.dp)
                            .testTag("drive_legacy_source_row_${src.id}"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(src.accentColorHex.toInt()).copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = Color(src.accentColorHex.toInt()),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = src.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Solo lectura · ID: ${src.folderId.take(14)}…",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                    maxLines = 1
                                )
                            }
                            Switch(
                                checked = src.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch { driveRepo.setSourceEnabled(src.id, enabled) }
                                },
                                colors = SwitchDefaults.colors(checkedTrackColor = Color(src.accentColorHex.toInt()))
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { migrationTargetSource = src },
                                enabled = auth.isSignedIn && !isMigratingSource,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("drive_legacy_migrate_btn_${src.id}")
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("Migrar a LUMA", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { scope.launch { driveRepo.deleteSource(src.id) } },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("drive_legacy_unlink_btn_${src.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Quitar de Luma sin borrar en Drive",
                                    tint = Color(0xFFE11D48),
                                    modifier = Modifier.size(17.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Quitar", color = Color(0xFFE11D48), maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceStructureRow(
    icon: ImageVector,
    tint: Color,
    pathLabel: String,
    subtitle: String,
    ready: Boolean
) {
    val palette = LocalFolioPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = pathLabel,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = palette.ink
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = palette.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ready) Color(0xFF16A34A) else palette.border)
        )
    }
}

@Composable
private fun LegacyMigrationDialog(
    source: DriveSourceEntity,
    isMigrating: Boolean,
    onMoveToLuma: () -> Unit,
    onCopyToLuma: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFolioPalette.current
    LumaFloatingDropdownDialog(
        onDismiss = onDismiss,
        alignment = Alignment.Center,
        transformOrigin = TransformOrigin(0.5f, 0.5f),
        maxWidth = 420.dp,
        maxHeightFraction = 0.72f,
        testTag = "drive_legacy_migration_dialog"
    ) { dismissAnim ->
        LumaDropdownHeader(
            title = "Migrar a LUMA/",
            subtitle = source.name,
            leadingIcon = Icons.AutoMirrored.Rounded.DriveFileMove,
            onDismiss = dismissAnim
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Los libros se enviarán a LUMA/Libros/ y los cuadernos .luma a LUMA/Cuadernos/. Nunca borramos tus archivos sin tu permiso.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted
            )

            TactileButton(
                onClick = onMoveToLuma,
                enabled = !isMigrating,
                cornerRadius = 14.dp,
                lipDepth = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("drive_migrate_move_confirm_btn")
            ) {
                if (isMigrating) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.onAccent)
                    Spacer(Modifier.width(8.dp))
                    Text("Migrando archivos…", fontWeight = FontWeight.Bold)
                } else {
                    Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Mover a LUMA (sin duplicados)", fontWeight = FontWeight.Bold)
                }
            }

            OutlinedButton(
                onClick = onCopyToLuma,
                enabled = !isMigrating,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("drive_migrate_copy_confirm_btn")
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("Copiar a LUMA (conservar originales)")
            }

            OutlinedButton(
                onClick = dismissAnim,
                enabled = !isMigrating,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Text("Cancelar")
            }
        }
    }
}

@Composable
fun DrivePrivacyDialog(onDismiss: () -> Unit) {
    val palette = LocalFolioPalette.current
    LumaFloatingDropdownDialog(
        onDismiss = onDismiss,
        alignment = Alignment.Center,
        transformOrigin = TransformOrigin(0.5f, 0.5f),
        maxWidth = 460.dp,
        maxHeightFraction = 0.8f,
        testTag = "drive_privacy_dialog"
    ) { dismissAnim ->
        LumaDropdownHeader(
            title = "Privacidad y seguridad",
            subtitle = "Tu nube, tus archivos, cero servidores propios",
            leadingIcon = Icons.Rounded.Shield,
            onDismiss = dismissAnim
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            PrivacyPoint(
                title = "Sin servidores intermedios",
                detail = "Luma se comunica directamente desde tu teléfono con la API oficial de Google Drive v3 (googleapis.com). Ningún archivo, enlace ni credencial pasa por servidores propios ni de terceros."
            )
            PrivacyPoint(
                title = "Espacio único LUMA/ en tu Drive",
                detail = "Al conectar tu cuenta, Luma crea o reutiliza automáticamente la carpeta LUMA/ (Libros, Cuadernos, series.json y config.json) para que tus dispositivos compartan siempre el mismo catálogo."
            )
            PrivacyPoint(
                title = "Tokens cifrados en tu dispositivo",
                detail = "Tus tokens de acceso y sesión OAuth se guardan únicamente en este dispositivo cifrados con AES-256-GCM mediante Android Keystore."
            )
            PrivacyPoint(
                title = "Revocación inmediata",
                detail = "Al pulsar 'Desconectar', Luma revoca el token ante Google y elimina tus credenciales locales al instante sin borrar tus archivos de Google Drive."
            )
        }
    }
}

@Composable
private fun PrivacyPoint(title: String, detail: String) {
    val palette = LocalFolioPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ChipShape12)
            .background(palette.surfaceAlt.copy(alpha = 0.65f))
            .border(1.dp, palette.border, ChipShape12)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.ink)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
    }
}
