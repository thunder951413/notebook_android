package io.github.notebook.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.notebook.android.sync.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

import android.content.Intent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.FileProvider
import java.io.File

private enum class SyncSettingsPage(val title: String) {
    Overview("同步设置"),
    Connection("连接配置"),
    Repair("同步状态与修复"),
    Backup("本地备份与数据安全"),
    Migration("旧仓库迁移"),
}

private data class SyncFeedback(val text: String, val error: Boolean = false)

@Composable
internal fun SettingsFlow(
    repo: SyncRepository,
    startWithSync: Boolean,
    startAtOverview: Boolean,
    onBack: () -> Unit,
    manage: @Composable (String, () -> Unit) -> Unit,
    encryptedUnlocked: Boolean = false,
) {
    val context = LocalContext.current
    var page by rememberSaveable {
        mutableStateOf(if (startAtOverview) SyncSettingsPage.Overview else null)
    }
    var autoSyncPending by rememberSaveable { mutableStateOf(startWithSync) }
    val homeScroll = rememberScrollState()
    val overviewScroll = rememberScrollState()
    val detailScroll = key(page) { rememberScrollState() }
    val scope = rememberCoroutineScope()
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val libraries = (appContext as NotebookApp).libraries
    var restoreOnly by rememberSaveable { mutableStateOf(false) }
    val restorePaused by repo.restorePaused.collectAsState()
    var pausing by remember { mutableStateOf(false) }
    var switchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var switching by remember { mutableStateOf(false) }
    var switchingMessage by remember { mutableStateOf("") }
    var showArchives by remember { mutableStateOf(false) }
    val lastSuccess by repo.lastSyncSuccess.collectAsState()

    var configured by remember { mutableStateOf(repo.hasRemoteConfiguration()) }
    var backend by remember { mutableStateOf(repo.syncBackend()) }
    var webdav by remember { mutableStateOf(repo.webdavSettings()) }
    var ssh by remember { mutableStateOf(repo.settings()) }
    var syncFeedback by remember { mutableStateOf<SyncFeedback?>(null) }
    var pageFeedback by remember { mutableStateOf<SyncFeedback?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var checkingV5Status by remember { mutableStateOf(false) }
    var v5Status by remember { mutableStateOf<WebdavV5RepositoryStatus?>(null) }
    var newKey by remember { mutableStateOf<HostKeyConfirmationRequiredException?>(null) }
    var changedKey by remember { mutableStateOf<HostKeyChangedException?>(null) }
    var repairing by remember { mutableStateOf(false) }
    val busy = syncing || testing || checkingV5Status || repairing || switching || pausing
    fun switchLibrary(action: suspend () -> Unit) {
        if (busy) return
        switching = true
        switchingMessage = "正在保存本机草稿…"
        switchJob = scope.launch {
            try {
                action()
                android.widget.Toast.makeText(appContext,
                    "已切换笔记库", android.widget.Toast.LENGTH_LONG).show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                syncFeedback = SyncFeedback("未切换笔记库。${error.localizedMessage ?: "请检查网络后重试"}", error = true)
                pageFeedback = null
            } finally {
                switching = false
            }
        }
    }
    if (switching) AlertDialog(
        onDismissRequest = {},
        title = { Text("正在切换笔记库") },
        text = { Column { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(switchingMessage, Modifier.padding(top = 12.dp)) } },
        confirmButton = { TextButton(onClick = {
            switchingMessage = "正在取消，等待本次读取结束…"
            switchJob?.cancel()
        }) { Text("取消") } },
    )
    if (showArchives) AlertDialog(
        onDismissRequest = { showArchives = false },
        title = { Text("原手机库 · 仅本机") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("旧库暂停同步，可找回手机独有的内容。切换不会删除当前笔记。")
                libraries.archives().forEach { id ->
                    TextButton(onClick = { showArchives = false; switchLibrary { libraries.select(id) } }) {
                        Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(libraries.savedAt(id))))
                    }
                }
            }
        },
        confirmButton = { TextButton({ showArchives = false }) { Text("取消") } },
    )

    fun refreshConfiguration() {
        backend = repo.syncBackend()
        configured = repo.hasRemoteConfiguration()
    }

    fun open(next: SyncSettingsPage?) {
        pageFeedback = null
        page = next
    }

    fun backFromOverview() {
        if (startAtOverview) onBack() else open(null)
    }

    suspend fun syncNow(prefix: String? = null) {
        if (syncing || testing || repairing) return
        syncing = true
        newKey = null
        changedKey = null
        pageFeedback = null
        fun report(text: String, error: Boolean = false) {
            syncFeedback = SyncFeedback(if (prefix == null) text else "$prefix · $text", error)
        }
        report("正在连接服务器…")
        try {
            repo.sync { report(it) }
            report(repo.syncCompletionMessage())
        } catch (error: CancellationException) {
            throw error
        } catch (error: HostKeyConfirmationRequiredException) {
            newKey = error
            report("首次连接需要确认服务器身份", error = true)
        } catch (error: HostKeyChangedException) {
            changedKey = error
            report("服务器身份已变化，需要确认", error = true)
        } catch (error: Exception) {
            report("同步失败：${describeSyncError(error)}", error = true)
        } finally {
            syncing = false
        }
    }

    LaunchedEffect(Unit) {
        if (autoSyncPending) {
            autoSyncPending = false
            if (configured) syncNow()
        }
    }

    // Keep scanned credentials in memory only, and show the destination before
    // changing settings or starting any network activity.
    var scanned by remember { mutableStateOf<ParsedQrConfig?>(null) }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val forRestore = restoreOnly
        restoreOnly = false
        val payload = result.contents ?: return@rememberLauncherForActivityResult
        runCatching { parseNotebookQrConfig(payload) }
            .onSuccess {
                if (forRestore && it !is ParsedQrConfig.Restore) {
                    syncFeedback = SyncFeedback("请扫描电脑端的「手机重同步码」。普通配置码会合并内容，未执行同步。", true)
                } else scanned = it
            }
            .onFailure { syncFeedback = SyncFeedback("无法读取或二维码已过期，请在电脑上重新生成", error = true) }
    }
    scanned?.let { parsed ->
        if (parsed is ParsedQrConfig.Restore) {
            var pending by remember(parsed) { mutableStateOf<Int?>(null) }
            LaunchedEffect(parsed) {
                try {
                    if (repo.hasRemoteConfiguration()) repo.pauseForRestore(true)
                    pending = repo.pendingUploadCount()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    scanned = null
                    syncFeedback = SyncFeedback("无法核对手机库，未切换。请检查存储空间后再试。", true)
                }
            }
            val target = android.net.Uri.parse(parsed.settings.baseUrl).host.orEmpty()
            AlertDialog(
                onDismissRequest = { scanned = null },
                title = { Text("以电脑为准重新同步？") },
                text = { Text(buildString {
                    append("$target · ${parsed.settings.remotePath}\n")
                    append("电脑有 ${parsed.expected.pages} 篇笔记、${parsed.expected.tasks} 项待办、${parsed.expected.assets} 个附件。\n\n")
                    if ((pending ?: 0) > 0) append("手机还有 $pending 条待上传更改，将留在原库。\n")
                    append("只下载到新库，核对一致后才切换。原库保留在本机并暂停同步，可从同步设置找回。新库之后正常双向同步。")
                }) },
                confirmButton = { Button(enabled = pending != null && !busy, onClick = {
                    scanned = null
                    switchLibrary { libraries.restore(parsed) { switchingMessage = it } }
                }) { Text("下载并核对") } },
                dismissButton = { TextButton({ scanned = null }) { Text("取消") } },
            )
            return@let
        }
        val summary = when (parsed) {
            is ParsedQrConfig.Restore -> return@let
            is ParsedQrConfig.Webdav -> with(parsed.settings) {
                val host = android.net.Uri.parse(baseUrl).host ?: "未知服务器"
                val mode = when (v5Mode) {
                    WebdavV5RolloutMode.OFF -> "稳定版 v4.1"
                    WebdavV5RolloutMode.READ_ONLY -> "v5 只读校验，仍写入 v4"
                    WebdavV5RolloutMode.DUAL_WRITE -> "实验性 v5 双写，仅用于独立测试目录"
                }
                "$host · $remotePath\n$mode\n将保存应用密码" +
                    (if (syncPassword.isNotBlank()) "和隐私同步密码" else "，未包含隐私同步密码") + "。"
            }
            is ParsedQrConfig.Ssh -> "旧版 SSH · ${parsed.settings.host}\n将保存旧仓库连接凭据。"
        }
        AlertDialog(
            onDismissRequest = { scanned = null },
            title = { Text("使用扫码配置并同步？") },
            text = { Text("$summary\n\n请确认目录正确。继续会替换当前连接配置，并立即同步本机与云端的更改。") },
            dismissButton = { TextButton({ scanned = null }) { Text("取消") } },
            confirmButton = { Button(enabled = !busy, onClick = {
                scanned = null
                runCatching {
                    when (parsed) {
                        is ParsedQrConfig.Restore -> error("请使用重同步入口")
                        is ParsedQrConfig.Webdav -> {
                            repo.saveWebdavSettings(parsed.settings)
                            webdav = repo.webdavSettings()
                            if (page == SyncSettingsPage.Migration) open(SyncSettingsPage.Connection)
                        }
                        is ParsedQrConfig.Ssh -> {
                            repo.saveSettings(parsed.settings)
                            ssh = repo.settings()
                            if (page == SyncSettingsPage.Connection) open(SyncSettingsPage.Migration)
                        }
                    }
                    refreshConfiguration()
                }.onSuccess { scope.launch { syncNow("已导入配置") } }
                 .onFailure { syncFeedback = SyncFeedback("同步配置保存失败，请重试", error = true) }
            }) { Text("保存并同步") } },
        )
    }

    fun scan() {
        restoreOnly = false
        pageFeedback = null
        scanner.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("请将取景框对准电脑端生成的同步配置二维码")
                .setBeepEnabled(false).setOrientationLocked(false),
        )
    }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                repo.importPrivateKey(uri, ssh.privateKeyPassphrase)
                ssh = ssh.copy(privateKeyPath = repo.settings().privateKeyPath)
                pageFeedback = SyncFeedback("私钥已导入")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                pageFeedback = SyncFeedback(error.localizedMessage ?: "无法导入私钥", error = true)
            }
        }
    }

    fun trustHost(fingerprint: String) {
        repo.trustHostKey(fingerprint)
        ssh = repo.settings()
        scope.launch { syncNow() }
    }

    newKey?.let { key ->
        HostIdentityDialog(
            title = "确认服务器身份",
            fingerprints = "SHA-256 指纹\n${key.actual}",
            confirmLabel = "指纹一致，信任并继续",
            onDismiss = { newKey = null },
        ) { newKey = null; trustHost(key.actual) }
    }
    changedKey?.let { key ->
        HostIdentityDialog(
            title = "服务器身份已变化",
            fingerprints = "原指纹\n${key.expected}\n\n新指纹\n${key.actual}",
            confirmLabel = "信任新指纹并继续",
            onDismiss = { changedKey = null },
        ) { changedKey = null; trustHost(key.actual) }
    }

    fun startRestore() {
        if (!busy) {
            pausing = true
            scope.launch {
                try {
                    if (repo.hasRemoteConfiguration()) repo.pauseForRestore(true)
                    syncFeedback = null
                    restoreOnly = true
                    scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt("扫描电脑「同步与连接 → 生成手机重同步码」").setBeepEnabled(false).setOrientationLocked(false))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    restoreOnly = false
                    syncFeedback = SyncFeedback("无法开始重同步，请检查相机及存储空间", true)
                } finally { pausing = false }
            }
        }
    }

    val overviewCard: @Composable () -> Unit = {
        if (repo.isOfflineArchive()) {
            Column(Modifier.padding(16.dp)) {
                Text("原手机库 · 已暂停同步")
                syncFeedback?.let { SyncFeedbackCard(it) }
                Button({ switchLibrary { libraries.select(libraries.primary) } }, enabled = !busy) { Text("返回当前笔记库") }
            }
        } else if (restorePaused) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("本机同步已暂停", style = MaterialTheme.typography.titleMedium)
                Text("继续从电脑重新同步，或恢复原连接。恢复原连接会上传本机更改。")
                syncFeedback?.let { SyncFeedbackCard(it) }
                TextButton(enabled = !busy, onClick = {
                    pausing = true
                    scope.launch {
                        try {
                            repo.pauseForRestore(false)
                            refreshConfiguration()
                            syncFeedback = null
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            syncFeedback = SyncFeedback("无法恢复同步，请检查存储空间", true)
                        } finally { pausing = false }
                    }
                }) { Text("恢复原连接并允许上传") }
            }
        } else SyncOverviewCard(
            configured, backend, lastSuccess, syncFeedback, syncing, busy,
            onSync = { scope.launch { syncNow() } },
            onScan = ::scan,
            onRestore = ::startRestore,
        )
    }

    val current = page
    when (current) {
        null -> ReferenceSettings(
            repo, onBack, { open(SyncSettingsPage.Overview) }, overviewCard, manage, homeScroll, encryptedUnlocked,
        )
        SyncSettingsPage.Overview -> SettingsScreen(current.title, ::backFromOverview, overviewScroll) {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) { overviewCard() }
            if (!restorePaused && configured && backend == SyncBackend.WEBDAV) SyncOverviewCounts(repo, busy, lastSuccess)
            if ((configured || restorePaused) && !repo.isOfflineArchive()) SettingsSection("从电脑恢复") {
                SettingsLink("从电脑重新同步", Icons.Default.QrCodeScanner, "先暂停本机同步，扫码下载并核对。原手机库保留", enabled = !busy, onClick = ::startRestore)
                if (libraries.archives().isNotEmpty()) {
                    SettingsDivider()
                    SettingsLink("查看原手机库", Icons.Default.History, "找回未上传的本机笔记") { showArchives = true }
                }
            }
            if (!repo.isOfflineArchive() && !restorePaused) SettingsSection("配置与维护") {
                SettingsLink("连接配置", Icons.Default.SettingsEthernet, "坚果云 WebDAV、扫码与隐私同步密钥") {
                    open(SyncSettingsPage.Connection)
                }
                SettingsDivider()
                SettingsLink("同步状态与修复", Icons.Default.Build, "待上传、冲突副本与异常记录") {
                    open(SyncSettingsPage.Repair)
                }
                SettingsDivider()
                SettingsLink("本地备份与数据安全", Icons.Default.VerifiedUser, "导出离线 ZIP 备份包、零覆盖安全恢复") {
                    open(SyncSettingsPage.Backup)
                }
                SettingsDivider()
                SettingsLink("旧仓库迁移", Icons.Default.History, "SSH/SFTP 与旧版 HTTP API") {
                    open(SyncSettingsPage.Migration)
                }
            }
        }
        else -> SettingsScreen(current.title, { open(SyncSettingsPage.Overview) }, detailScroll) {
            val revealFeedback = busy || pageFeedback?.error == true
            LaunchedEffect(current, revealFeedback) {
                if (revealFeedback) detailScroll.animateScrollTo(0)
            }
            pageFeedback?.let { SyncFeedbackCard(it) }
            syncFeedback?.takeIf { pageFeedback == null }?.let { SyncFeedbackCard(it, syncing) }
            when (current) {
                SyncSettingsPage.Connection -> WebdavConnection(
                    settings = webdav,
                    update = { updated ->
                        val modeChanged = updated.v5Mode != webdav.v5Mode
                        webdav = updated
                        if (modeChanged && updated.baseUrl.isNotBlank() && updated.username.isNotBlank() && updated.appPassword.isNotBlank() && updated.remotePath.isNotBlank()) {
                            runCatching { repo.saveWebdavSettings(updated) }.onFailure {
                                webdav = repo.webdavSettings()
                                pageFeedback = SyncFeedback("无法保存同步模式，请重试", error = true)
                            }
                        }
                    },
                    busy = busy,
                    checkingV5 = checkingV5Status,
                    v5Status = v5Status,
                    onScan = ::scan,
                    onInspectV5 = {
                        checkingV5Status = true
                        pageFeedback = SyncFeedback("正在检查远端 WebDAV v5 协议状态…")
                        scope.launch {
                            try {
                                if (webdav.baseUrl.isNotBlank() && webdav.username.isNotBlank() && webdav.appPassword.isNotBlank() && webdav.remotePath.isNotBlank()) {
                                    repo.saveWebdavSettings(webdav)
                                    webdav = repo.webdavSettings()
                                    refreshConfiguration()
                                }
                                val status = repo.inspectWebdavV5Status(webdav)
                                v5Status = status
                                pageFeedback = SyncFeedback("远端协议状态检查完成（v4 设备 ${status.v4DeviceCount} 台 · v5 设备 ${status.v5DeviceCount} 台）。")
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                pageFeedback = SyncFeedback("协议状态检查失败：${describeSyncError(error)}", error = true)
                            } finally {
                                checkingV5Status = false
                            }
                        }
                    },
                    onTest = {
                        testing = true
                        pageFeedback = SyncFeedback("正在检测连接…")
                        scope.launch {
                            try {
                                val result = repo.testWebdav(webdav)
                                pageFeedback = when {
                                    !result.ok -> SyncFeedback("连接失败：${result.message}", error = true)
                                    result.remotePathExists -> SyncFeedback("连接正常（${result.latencyMs} ms），远端目录可访问。")
                                    else -> SyncFeedback("连接正常。首次同步时会创建远端目录。")
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                pageFeedback = SyncFeedback("连接失败：${describeSyncError(error)}", error = true)
                            } finally {
                                testing = false
                            }
                        }
                    },
                    onSave = {
                        runCatching { repo.saveWebdavSettings(webdav) }
                            .onSuccess {
                                webdav = repo.webdavSettings()
                                refreshConfiguration()
                                scope.launch { syncNow() }
                            }
                            .onFailure { pageFeedback = SyncFeedback(it.localizedMessage ?: "同步配置保存失败", error = true) }
                    },
                )
                SyncSettingsPage.Repair -> {
                    if (backend == SyncBackend.WEBDAV && configured) {
                        SyncHealthCard(repo, busy, lastSuccess) { action ->
                            repairing = true
                            pageFeedback = SyncFeedback("正在处理同步记录…")
                            scope.launch {
                                try {
                                    when (action) {
                                        SyncRepair.Reread -> repo.resetSyncReadPositions()
                                        SyncRepair.Republish -> repo.republishAll()
                                        SyncRepair.Rebuild -> repo.rebuildOwnJournal()
                                        SyncRepair.Retry -> repo.retrySyncIssues()
                                        SyncRepair.Dismiss -> repo.dismissSyncIssues()
                                    }
                                    pageFeedback = SyncFeedback("已处理同步记录")
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    pageFeedback = SyncFeedback("修复失败：${describeSyncError(error)}", error = true)
                                    return@launch
                                } finally {
                                    repairing = false
                                }
                                if (action.syncAfter) syncNow()
                            }
                        }
                    } else {
                        Text("配置坚果云 WebDAV 后，可以查看异常记录并执行修复。")
                        OutlinedButton({ open(SyncSettingsPage.Connection) }) { Text("打开连接配置") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                runCatching {
                                    val statusFile = repo.exportSyncDiagnostics()
                                    val shareCopy = File(File(context.cacheDir, "exports").apply { mkdirs() }, "notebook-sync-status.json")
                                    statusFile.copyTo(shareCopy, overwrite = true)
                                    shareCopy
                                }.onSuccess { shareCopy ->
                                    pageFeedback = SyncFeedback("同步诊断已保存（仅实体标识与校验值）")
                                    runCatching {
                                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", shareCopy)
                                        val share = Intent(Intent.ACTION_SEND).setType("application/json")
                                            .putExtra(Intent.EXTRA_STREAM, uri)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        context.startActivity(Intent.createChooser(share, "分享同步状态诊断"))
                                    }
                                }.onFailure {
                                    if (it is CancellationException) throw it
                                    pageFeedback = SyncFeedback("诊断导出失败：${it.localizedMessage}", error = true)
                                }
                            }
                        }, enabled = !busy) { Text("导出同步诊断") }
                    }
                    DiagnosticLogViewerSection(initialFilter = "SYNC")
                }
                SyncSettingsPage.Backup -> LocalBackupSafetyContent(repo, encryptedUnlocked)
                SyncSettingsPage.Migration -> LegacyMigration(
                    ssh, { ssh = it }, backend, busy, ::scan,
                    onImportKey = { keyPicker.launch(arrayOf("*/*")) },
                    onClearKey = {
                        repo.clearPrivateKey()
                        ssh = ssh.copy(privateKeyPath = "", privateKeyPassphrase = "")
                    },
                    onSave = { updated ->
                        ssh = updated
                        repo.saveSettings(updated)
                        refreshConfiguration()
                        scope.launch { syncNow() }
                    },
                    onWebdav = { open(SyncSettingsPage.Connection) },
                )
                SyncSettingsPage.Overview -> Unit
            }
        }
    }
}

@Composable
private fun SyncOverviewCard(
    configured: Boolean,
    backend: SyncBackend,
    lastSuccess: Long?,
    feedback: SyncFeedback?,
    syncing: Boolean,
    busy: Boolean,
    onSync: () -> Unit,
    onScan: () -> Unit,
    onRestore: () -> Unit,
) {
    val title = when {
        !configured -> "连接电脑上的笔记"
        backend == SyncBackend.SSH -> "SSH/SFTP 迁移"
        backend == SyncBackend.API -> "旧版 HTTP API"
        else -> "坚果云 WebDAV"
    }
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.CloudSync, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    if (configured) lastSyncLabel(lastSuccess) else "使用手机重同步码下载并核对，原手机库保留",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (feedback != null) SyncFeedbackCard(feedback, syncing)
        Button(
            onClick = if (configured) onSync else onRestore,
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy,
        ) {
            Icon(if (configured) Icons.Default.Sync else Icons.Default.QrCodeScanner, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (configured) "立即同步" else "从电脑重新同步")
        }
        if (!configured) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("需要合并两端内容？", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onScan, enabled = !busy) { Text("扫码配置") }
            }
        }
    }
}

private fun lastSyncLabel(lastSuccess: Long?): String {
    if (lastSuccess == null) return "尚未成功同步"
    val relative = android.text.format.DateUtils.getRelativeTimeSpanString(
        lastSuccess, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
    )
    return "上次成功同步：$relative"
}

@Composable
private fun SyncOverviewCounts(repo: SyncRepository, busy: Boolean, lastSuccess: Long?) {
    var counts by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(busy, lastSuccess) {
        if (!busy) {
            counts = try {
                repo.pendingUploadCount() to repo.conflictCopyCount()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
    }
    counts?.let { (pending, conflicts) ->
        Text(
            "等待上传 $pending 条 · 冲突副本 $conflicts 篇",
            Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SyncFeedbackCard(feedback: SyncFeedback, working: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val fraction = remember(feedback.text, working) {
        if (working) parseSyncProgressFraction(feedback.text) else null
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("sync-feedback-card"),
        color = if (feedback.error) colors.errorContainer else colors.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(feedback.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (fraction != null) {
                    Text("${(fraction * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                }
            }
            if (working) {
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().testTag("sync-progress-bar"),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().testTag("sync-progress-bar"),
                    )
                }
            }
        }
    }
}

@Composable
private fun WebdavConnection(
    settings: WebdavSettings,
    update: (WebdavSettings) -> Unit,
    busy: Boolean,
    checkingV5: Boolean,
    v5Status: WebdavV5RepositoryStatus?,
    onScan: () -> Unit,
    onInspectV5: () -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
) {
    val focus = LocalFocusManager.current
    Text("坚果云 WebDAV", style = MaterialTheme.typography.titleLarge)
    Button(onScan, Modifier.fillMaxWidth(), enabled = !busy) {
        Icon(Icons.Default.QrCodeScanner, null)
        Spacer(Modifier.width(8.dp))
        Text("扫描电脑端配置二维码")
    }
    Text(
        "在电脑端打开「设置 → 同步与连接 → 生成配置二维码」。手动填写时，请在坚果云网页版的安全选项中生成应用密码。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(settings.baseUrl, { update(settings.copy(baseUrl = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("服务器地址") })
    OutlinedTextField(settings.username, { update(settings.copy(username = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("用户名") })
    OutlinedTextField(settings.appPassword, { update(settings.copy(appPassword = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("应用密码") }, visualTransformation = PasswordVisualTransformation())
    OutlinedTextField(settings.remotePath, { update(settings.copy(remotePath = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("远程目录") })
    OutlinedTextField(
        settings.syncPassword, { update(settings.copy(syncPassword = it)) }, Modifier.fillMaxWidth(),
        enabled = !busy, singleLine = true, label = { Text("隐私同步密钥（可选）") },
        visualTransformation = PasswordVisualTransformation(),
        supportingText = {
            Text("各设备使用同一密钥后，私密笔记、附件和历史会加密同步。密钥只保存在设备上，请保留以便恢复。未配置密钥时，私密内容仅保存在本机。")
        },
    )
    SettingsSection("实验特性：WebDAV v5 分段因果同步（阶段 C）") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "日常使用请选择 v4.1。只读模式仍会写入 v4。双写仅用于独立测试目录，请保留原始备份。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            var confirmDualWrite by remember { mutableStateOf(false) }
            if (confirmDualWrite) AlertDialog(
                onDismissRequest = { confirmDualWrite = false },
                title = { Text("开启实验性双写？") },
                text = { Text("确认「${settings.remotePath}」是独立测试目录，并已另存备份。") },
                confirmButton = { TextButton({
                    confirmDualWrite = false
                    update(settings.copy(v5Mode = WebdavV5RolloutMode.DUAL_WRITE))
                }, enabled = !busy) { Text("开启双写") } },
                dismissButton = { TextButton({ confirmDualWrite = false }) { Text("取消") } },
            )
            val modeOptions = listOf(
                WebdavV5RolloutMode.OFF to "稳定默认（仅 v4.1）",
                WebdavV5RolloutMode.READ_ONLY to "阶段 C 只读校验",
                WebdavV5RolloutMode.DUAL_WRITE to "阶段 C 分段双写",
            )
            for ((mode, label) in modeOptions) {
                val selected = settings.v5Mode == mode
                if (selected) {
                    Button(
                        onClick = { update(settings.copy(v5Mode = mode)) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) { Text(label) }
                } else {
                    OutlinedButton(
                        onClick = {
                            if (mode == WebdavV5RolloutMode.DUAL_WRITE) confirmDualWrite = true
                            else update(settings.copy(v5Mode = mode))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) { Text(label) }
                }
            }
            OutlinedButton(
                onClick = { focus.clearFocus(); onInspectV5() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
            ) {
                Text(if (checkingV5) "正在检查远端协议…" else "检查远端协议状态")
            }
            v5Status?.let { status ->
                HorizontalDivider()
                val manifestDesc = if (status.manifestReadProtocol != null && status.manifestWriteProtocol != null) {
                    "readProtocol=${status.manifestReadProtocol} · writeProtocol=${status.manifestWriteProtocol}"
                } else {
                    "未创建 protocol.json（纯 v4.1 仓库）"
                }
                Text("协议清单：$manifestDesc", style = MaterialTheme.typography.bodySmall)
                Text("设备统计：v4 日志设备 ${status.v4DeviceCount} 台 · v5 分段设备 ${status.v5DeviceCount} 台", style = MaterialTheme.typography.bodySmall)
                Text(
                    "v4 写入门禁：" + if (status.canWriteV4) "允许兼容写入" else "已锁定为 v5 写入（需启用分段双写或升级客户端）",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    Text(
        "本机访问私密文件夹由设备锁保护，本地数据依赖 Android 系统存储加密。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ focus.clearFocus(); onTest() }, Modifier.weight(1f), enabled = !busy) { Text("检测连接") }
        Button({ focus.clearFocus(); onSave() }, Modifier.weight(1f), enabled = !busy) { Text("保存并同步") }
    }
}

@Composable
private fun LegacyMigration(
    settings: SshSettings,
    update: (SshSettings) -> Unit,
    backend: SyncBackend,
    busy: Boolean,
    onScan: () -> Unit,
    onImportKey: () -> Unit,
    onClearKey: () -> Unit,
    onSave: (SshSettings) -> Unit,
    onWebdav: () -> Unit,
) {
    var port by remember(settings.port) { mutableStateOf(settings.port.toString()) }
    val validPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
    Text("旧配置会保留。完成迁移后，请切换到坚果云 WebDAV 进行日常同步。", style = MaterialTheme.typography.bodySmall)
    if (backend == SyncBackend.API) {
        Text("当前使用旧版 HTTP API，可在同步概览继续同步已有仓库。", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onWebdav) { Text("打开坚果云配置") }
    HorizontalDivider()
    Text("SSH/SFTP", style = MaterialTheme.typography.titleLarge)
    OutlinedButton(onScan, enabled = !busy) { Text("扫描旧配置二维码") }
    OutlinedTextField(settings.host, { update(settings.copy(host = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("服务器地址") })
    OutlinedTextField(port, { port = it }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, isError = validPort == null, label = { Text("端口") })
    OutlinedTextField(settings.username, { update(settings.copy(username = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("用户名") })
    OutlinedTextField(settings.password, { update(settings.copy(password = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("密码（可选）") }, visualTransformation = PasswordVisualTransformation())
    OutlinedTextField(settings.path, { update(settings.copy(path = it)) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("远程目录") })
    HorizontalDivider()
    Text("SSH 私钥", style = MaterialTheme.typography.titleMedium)
    if (settings.privateKeyPath.isNotBlank()) Text("已导入私钥", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        settings.privateKeyPassphrase, { update(settings.copy(privateKeyPassphrase = it)) }, Modifier.fillMaxWidth(),
        enabled = !busy, singleLine = true, label = { Text("私钥口令（可选）") },
        visualTransformation = PasswordVisualTransformation(),
    )
    OutlinedButton(onImportKey, enabled = !busy) { Text(if (settings.privateKeyPath.isBlank()) "导入私钥文件" else "重新导入私钥") }
    if (settings.privateKeyPath.isNotBlank()) OutlinedButton(onClearKey, enabled = !busy) { Text("清除私钥") }
    if (settings.fingerprint.isNotBlank()) Text("已信任主机指纹：${settings.fingerprint}", style = MaterialTheme.typography.bodySmall)
    Button(
        onClick = {
            validPort?.let { onSave(settings.copy(port = it)) }
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = !busy && validPort != null,
    ) { Text("保存旧配置并迁移") }
}

@Composable
private fun HostIdentityDialog(
    title: String,
    fingerprints: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Security, null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("请与服务器管理员提供的指纹核对，确认一致后再继续。")
                Text(fingerprints, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}

private enum class SyncRepair(
    val label: String,
    val confirmation: String = "",
    val detail: String = "",
    val confirmLabel: String = "开始并同步",
    val syncAfter: Boolean = true,
) {
    Reread(
        "重新读取云端",
        "重新读取全部云端记录？",
        "忽略本机记住的读取位置，从头核对坚果云上所有设备的记录。已有内容不会被删除或重复，记录多时会多用一些流量。",
    ),
    Republish(
        "重新上传本机",
        "重新上传本机全部内容？",
        "把本机所有笔记、附件和设置重新排队上传，作为当前版本的后续版本。其他设备会自动合并，不会产生重复笔记。",
    ),
    Rebuild(
        "重建本机日志",
        "重建本机日志？",
        "重建会保留一份损坏日志的副本，再重新上传本机内容。日志序号从原处继续，其他设备已读取的内容不会重复或丢失。",
        "重建并重新上传",
    ),
    Retry("重试异常记录", syncAfter = false),
    Dismiss(
        "删除异常记录",
        "删除异常记录？",
        "本机会停止尝试读取这些云端记录。其他设备上的原始记录和本机笔记会保留。此操作无法撤销。",
        "删除",
        syncAfter = false,
    ),
}

@Composable
private fun SyncHealthCard(
    repo: SyncRepository,
    busy: Boolean,
    lastSuccess: Long?,
    onRepair: (SyncRepair) -> Unit,
) {
    var confirmation by remember { mutableStateOf<SyncRepair?>(null) }
    var readError by remember { mutableStateOf(false) }
    var issues by remember { mutableStateOf<WebdavSyncIssues?>(null) }

    LaunchedEffect(busy, lastSuccess) {
        if (!busy) {
            try {
                issues = repo.syncIssues()
                readError = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                readError = true
            }
        }
    }

    SettingsSection("同步状态") {
        Text(lastSyncLabel(lastSuccess), Modifier.padding(start = 12.dp, top = 12.dp), style = MaterialTheme.typography.bodySmall)
        Box(Modifier.padding(bottom = 12.dp)) { SyncOverviewCounts(repo, busy, lastSuccess) }
    }

    SettingsSection("修复") {
        SettingsLink(SyncRepair.Reread.label, Icons.Default.CloudDownload, "其他设备的修改还未出现在本机", enabled = !busy) {
            confirmation = SyncRepair.Reread
        }
        SettingsDivider()
        SettingsLink(SyncRepair.Republish.label, Icons.Default.CloudUpload, "云端目录被清空或新设备缺少笔记", enabled = !busy) {
            confirmation = SyncRepair.Republish
        }
    }
    Text(
        "多台设备同时编辑同一篇笔记时，本机版本会保留，另一版本另存为冲突副本，可对比后删除。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (readError) Text("无法读取同步问题", color = MaterialTheme.colorScheme.error)

    issues?.takeUnless { it.isEmpty }?.let { found ->
        SettingsSection("需要处理的同步问题") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val ownDevice = repo.ownDeviceId()
                if (found.v5Warnings > 0) Text(
                    "v5 校验有 ${found.v5Warnings} 条提示。请保留 v4 日志，检查网络后重新同步，确认另一端的内容完整。",
                    style = MaterialTheme.typography.bodySmall,
                )
                found.blocked.forEach { record ->
                    val device = if (record.deviceId == ownDevice) "本机" else "设备 ${record.deviceId.take(8)}"
                    val reason = when (record.code) {
                        WebdavBlockCode.JOURNAL_CORRUPT -> "日志含有无法解析的记录"
                        WebdavBlockCode.HEAD_CORRUPT -> "提交标记损坏"
                        WebdavBlockCode.JOURNAL_TRUNCATED -> "日志被截断，部分记录丢失"
                        WebdavBlockCode.JOURNAL_MISSING -> "日志文件缺失"
                        WebdavBlockCode.JOURNAL_TOO_LARGE -> "日志超过 100 MB"
                    }
                    Text("$device：$reason。请在该设备上选择「重建本机日志」。", style = MaterialTheme.typography.bodySmall)
                }
                if (found.blocked.any { it.deviceId == ownDevice }) {
                    Button({ confirmation = SyncRepair.Rebuild }, enabled = !busy) { Text(SyncRepair.Rebuild.label) }
                }
                found.quarantined.groupingBy { it.reason }.eachCount().forEach { (reason, count) ->
                    Text("$count 条：${syncIssueSummary(reason)}", style = MaterialTheme.typography.bodySmall)
                }
                if (found.quarantined.isNotEmpty()) {
                    OutlinedButton({ onRepair(SyncRepair.Retry) }, enabled = !busy) { Text(SyncRepair.Retry.label) }
                    OutlinedButton({ confirmation = SyncRepair.Dismiss }, enabled = !busy) { Text(SyncRepair.Dismiss.label) }
                }
            }
        }
    }

    confirmation?.let { action ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(action.confirmation) },
            text = { Text(action.detail) },
            confirmButton = {
                Button({
                    confirmation = null
                    onRepair(action)
                }, enabled = !busy) { Text(action.confirmLabel) }
            },
            dismissButton = { TextButton({ confirmation = null }) { Text("取消") } },
        )
    }
}

private fun syncIssueSummary(reason: String) = when (reason) {
    "needs-key" -> "需要隐私同步密钥，填写后会自动读取"
    "bad-key" -> "隐私同步密钥不匹配，请确认各设备使用同一密钥"
    "unknown-type" -> "来自更新版本的记录，升级应用后会自动读取"
    "missing-object" -> "云端文件缺失，请在产生该内容的设备上重新上传本机后重试"
    "object-corrupt" -> "云端文件已损坏，请在产生该内容的设备上重新上传本机后重试"
    "workspace-mismatch" -> "属于其他工作区，可以删除"
    else -> "记录内容不正确，升级应用后会重试一次"
}
