package com.infinity.dailygroupmessenger.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.infinity.dailygroupmessenger.bot.data.HeartbeatMode
import com.infinity.dailygroupmessenger.bot.data.WakeLockMode
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderConfig
import com.infinity.dailygroupmessenger.bot.data.RunWindow
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.model.CleanCopyConfig
import com.infinity.dailygroupmessenger.bot.model.JoinApproverConfig
import com.infinity.dailygroupmessenger.bot.model.KeywordResponderConfig
import com.infinity.dailygroupmessenger.bot.model.KeywordRule
import com.infinity.dailygroupmessenger.bot.model.NativeModuleType
import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeModules
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val ENGINE_PYTHON_LABEL = "Python 3.13"
private const val ENGINE_NATIVE_LABEL = "Kotlin Native"

internal fun moduleLabel(module: NativeModuleType?): String = when (module) {
    NativeModuleType.JOIN_APPROVER -> "Join Approver"
    NativeModuleType.CLEAN_COPY -> "Clean Copy"
    NativeModuleType.QUEUE_POSTER -> "Queue Poster"
    NativeModuleType.KEYWORD_RESPONDER -> "Keyword Responder"
    null -> "Native"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BotsScreen(
    vm: BotsViewModel,
    batteryOk: Boolean,
    onFixBattery: () -> Unit,
    notificationsOk: Boolean,
    onFixNotifications: () -> Unit,
    addRequested: Boolean,
    onAddHandled: () -> Unit
) {
    val bots by vm.bots.collectAsState()
    val states by vm.runningStates.collectAsState()
    val runningCount by vm.runningCount.collectAsState()
    val hostSettings by vm.hostSettings.collectAsState()

    var showEngineChoice by remember { mutableStateOf(false) }
    var editorBot by remember { mutableStateOf<BotConfig?>(null) }
    var editorIsNew by remember { mutableStateOf(false) }
    var toolsBot by remember { mutableStateOf<BotConfig?>(null) }
    var deletingBot by remember { mutableStateOf<BotConfig?>(null) }
    var logBot by remember { mutableStateOf<BotConfig?>(null) }
    var settingsExpanded by remember { mutableStateOf(!batteryOk) }
    val backupMessage by vm.backupMessage.collectAsState()
    val pendingRestore by vm.pendingRestore.collectAsState()
    val backupSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) vm.exportBackup(uri)
    }
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.prepareRestore(uri)
    }

    LaunchedEffect(addRequested) {
        if (addRequested) {
            showEngineChoice = true
            onAddHandled()
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val active = runningCount > 0
                    Text(
                        if (active) "$runningCount bot${if (runningCount == 1) "" else "s"} running" else "Bot host idle",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.startAll() }, enabled = bots.any { it.enabled }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Start all")
                        }
                        OutlinedButton(onClick = { vm.stopAll() }, enabled = active) { Text("Stop all") }
                    }
                    if (!batteryOk) {
                        HostWarning("Battery optimization may stop your bots.", "Fix", onFixBattery)
                    }
                    if (!notificationsOk) {
                        HostWarning("Notifications are off, so you won't see bot alerts.", "Enable", onFixNotifications)
                    }
                    HorizontalDivider()
                    TextButton(onClick = { settingsExpanded = !settingsExpanded }) {
                        Text("Keep-alive settings")
                        Spacer(Modifier.size(4.dp))
                        Icon(
                            if (settingsExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (settingsExpanded) "Collapse" else "Expand",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    if (settingsExpanded) {
                        Text("Heartbeat", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HeartbeatMode.values().forEach { mode ->
                                FilterChip(
                                    selected = hostSettings.heartbeat == mode,
                                    onClick = { vm.setHeartbeat(mode) },
                                    label = { Text(mode.label) }
                                )
                            }
                        }
                        Text("CPU wake lock", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WakeLockMode.values().forEach { mode ->
                                FilterChip(
                                    selected = hostSettings.wakeLock == mode,
                                    onClick = { vm.setWakeLock(mode) },
                                    label = { Text(mode.label) }
                                )
                            }
                        }
                        if (hostSettings.wakeLock == WakeLockMode.ALWAYS) {
                            Text(
                                "Always-on keeps the CPU awake and increases battery drain while unplugged.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        BatteryOptimizationRow()
                    }
                    HorizontalDivider()
                    Text("Backup", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { backupSaver.launch("tg-scheduler-bots.json") },
                            enabled = bots.isNotEmpty()
                        ) { Text("Back up bots") }
                        OutlinedButton(onClick = { restorePicker.launch(arrayOf("application/json", "text/*", "*/*")) }) {
                            Text("Restore")
                        }
                    }
                    Text(
                        "Backups include bot settings, Python scripts and helper files, but never tokens or secrets.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (bots.isEmpty()) {
            item { EmptyBots(onAdd = { showEngineChoice = true }) }
        }

        items(bots, key = { it.id }) { bot ->
            val state = states[bot.id]
            val running = state?.status in setOf(
                BotStatus.STARTING, BotStatus.RUNNING, BotStatus.RECONNECTING, BotStatus.STOPPING
            )
            BotCard(
                bot = bot,
                status = state?.status ?: BotStatus.STOPPED,
                startedAtMs = state?.startedAtEpochMs,
                restarts = state?.restarts ?: 0,
                lastLogLine = state?.lastLogLine,
                lastError = state?.lastError,
                running = running,
                onToggle = { vm.toggleBot(bot, it) },
                onLogs = { logBot = bot },
                onEdit = { editorBot = bot; editorIsNew = false },
                onDelete = { deletingBot = bot },
                onTools = if ((bot.engine == BotEngineType.ACCOUNT_FORWARDER || bot.engine == BotEngineType.SAVED_MESSAGES_SHARER) && running) ({ toolsBot = bot }) else null
            )
        }

        item { Spacer(Modifier.height(72.dp)) }
    }

    toolsBot?.let { bot -> ForwarderToolsDialog(bot = bot, onDismiss = { toolsBot = null }) }

    pendingRestore?.let { plan ->
        AlertDialog(
            onDismissRequest = { vm.cancelRestore() },
            title = { Text("Restore ${plan.bots.size} bot(s)?") },
            text = {
                Text(
                    "${plan.added} new, ${plan.updatedIds.size} will be updated" +
                        (if (plan.updatedIds.isNotEmpty()) " (running ones are stopped; their tokens and secrets are kept)" else "") +
                        ". New bots start switched off and need their tokens entered."
                )
            },
            confirmButton = { TextButton(onClick = { vm.applyRestore() }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { vm.cancelRestore() }) { Text("Cancel") } }
        )
    }
    backupMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.clearBackupMessage() },
            title = { Text("Backup") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { vm.clearBackupMessage() }) { Text("OK") } }
        )
    }

    if (showEngineChoice) {
        AlertDialog(
            onDismissRequest = { showEngineChoice = false },
            title = { Text("Add Bot") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose how this bot should run:", style = MaterialTheme.typography.bodyMedium)
                    listOf(
                        "Import Python Bot" to "Python 3.13 script in the isolated runtime companion.",
                        "Create Native Kotlin Bot" to "Built-in module: join approver, clean copy, queue poster, keyword responder.",
                        "Create Channel Forwarder" to "Forwards new channel posts as your logged-in account, e.g. into your queue poster bot.",
                        "Create Saved Messages Sharer" to "Shares files or media from your Telegram Saved Messages to a group or channel."
                    ).forEach { (title, subtitle) ->
                        val icon = when {
                            title.startsWith("Import") -> Icons.Default.Code
                            title.contains("Forwarder") -> Icons.Default.Sync
                            title.contains("Saved Messages") -> Icons.Default.Share
                            else -> Icons.Default.SmartToy
                        }
                        Card(
                            onClick = {
                                val engine = when {
                                    title.startsWith("Import") -> BotEngineType.PYTHON_SCRIPT
                                    title.contains("Forwarder") -> BotEngineType.ACCOUNT_FORWARDER
                                    title.contains("Saved Messages") -> BotEngineType.SAVED_MESSAGES_SHARER
                                    else -> BotEngineType.KOTLIN_NATIVE
                                }
                                showEngineChoice = false
                                editorBot = BotConfig(name = "", engine = engine)
                                editorIsNew = true
                            }
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.size(12.dp))
                                Column {
                                    Text(title, fontWeight = FontWeight.SemiBold)
                                    Text(subtitle, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showEngineChoice = false }) { Text("Cancel") }
            }
        )
    }

    editorBot?.let { bot ->
        BotEditorDialog(
            vm = vm,
            bot = bot,
            isNew = editorIsNew,
            onDismiss = { editorBot = null; vm.clearTokenTest() },
            onSave = { updated ->
                if (editorIsNew) vm.addBot(updated) else vm.updateBot(updated)
                editorBot = null
                vm.clearTokenTest()
            }
        )
    }

    deletingBot?.let { bot ->
        AlertDialog(
            onDismissRequest = { deletingBot = null },
            title = { Text("Delete ${bot.name.ifBlank { "bot" }}?") },
            text = {
                Text(
                    "The bot will be stopped and its local workspace " +
                        "(filesDir/bots/${bot.id.take(8)}… containing scripts, env vars and data) will be wiped."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        vm.deleteBot(bot.id)
                        deletingBot = null
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deletingBot = null }) { Text("Cancel") }
            }
        )
    }

    logBot?.let { bot ->
        BotLogDialog(vm = vm, bot = bot, onDismiss = { logBot = null })
    }
}

/** Ticks on its own, so only this label recomposes every second, not the whole bot list. */
@Composable
private fun UptimeText(startedAtMs: Long) {
    var now by remember(startedAtMs) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAtMs) {
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            now = System.currentTimeMillis()
        }
    }
    Text(formatUptime((now - startedAtMs).coerceAtLeast(0L)), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun BotCard(
    bot: BotConfig,
    status: String,
    startedAtMs: Long?,
    restarts: Int,
    lastLogLine: String?,
    lastError: String?,
    running: Boolean,
    onToggle: (Boolean) -> Unit,
    onLogs: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTools: (() -> Unit)? = null
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        bot.name.ifBlank { "Unnamed bot" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        when (bot.engine) {
                            BotEngineType.PYTHON_SCRIPT -> ENGINE_PYTHON_LABEL
                            BotEngineType.ACCOUNT_FORWARDER -> "Channel Forwarder (your account)"
                            BotEngineType.SAVED_MESSAGES_SHARER -> "Saved Messages Sharer (your account)"
                            BotEngineType.KOTLIN_NATIVE -> "$ENGINE_NATIVE_LABEL · ${moduleLabel(bot.nativeModule)}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = running, onCheckedChange = onToggle)
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(status)
                startedAtMs?.let { UptimeText(it) }
                if (restarts > 0) {
                    Text(
                        "$restarts auto-restart${if (restarts == 1) "" else "s"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                if (!bot.enabled) {
                    Text("Disabled", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }
            }

            if (lastError != null && status == BotStatus.ERROR) {
                Text(
                    lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(8.dp))
                        .padding(8.dp)
                )
            } else {
                Text(
                    lastLogLine ?: "No activity yet.",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onLogs) {
                    Icon(Icons.Default.History, contentDescription = "Logs for ${bot.name.ifBlank { "bot" }}")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit ${bot.name.ifBlank { "bot" }}")
                }
                if (onTools != null) {
                    IconButton(onClick = onTools) {
                        Icon(Icons.Default.Build, contentDescription = "Forwarder tools for ${bot.name.ifBlank { "bot" }}")
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete ${bot.name.ifBlank { "bot" }}",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(status: String) {
    val color = when (status) {
        BotStatus.RUNNING -> MaterialTheme.colorScheme.primary
        BotStatus.STARTING, BotStatus.RECONNECTING -> MaterialTheme.colorScheme.tertiary
        BotStatus.STOPPING -> MaterialTheme.colorScheme.secondary
        BotStatus.ERROR -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Text(
            status.lowercase().replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.labelLarge,
            color = color
        )
    }
}

@Composable
private fun HostWarning(message: String, actionLabel: String, onAction: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(8.dp))
            .padding(start = 10.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.size(8.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun EmptyBots(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            Icons.Default.SmartToy,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.outline
        )
        Text("No bots yet", style = MaterialTheme.typography.titleMedium)
        Text(
            "Import a Python script, create a built-in bot, or forward channel posts from your account.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(onClick = onAdd) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text("Add a bot")
        }
    }
}

private fun formatUptime(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0)
    val h = totalSec / 3_600
    val m = (totalSec % 3_600) / 60
    val s = totalSec % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun BotEditorDialog(
    vm: BotsViewModel,
    bot: BotConfig,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (BotConfig) -> Unit
) {
    val ctx = LocalContext.current
    val tokenTest by vm.tokenTest.collectAsState()

    var name by remember { mutableStateOf(bot.name) }
    var token by remember { mutableStateOf(bot.botToken) }
    var autoStart by remember { mutableStateOf(bot.autoStartOnBoot) }
    var autoRestart by remember { mutableStateOf(bot.autoRestartOnCrash) }
    var runWindow by remember { mutableStateOf(bot.runWindow) }

    var module by remember { mutableStateOf(bot.nativeModule ?: NativeModuleType.JOIN_APPROVER) }
    var joinCfg by remember {
        mutableStateOf(NativeModules.decodeOr(bot.moduleConfigJson, JoinApproverConfig.serializer(), JoinApproverConfig()))
    }
    var cleanCfg by remember {
        mutableStateOf(NativeModules.decodeOr(bot.moduleConfigJson, CleanCopyConfig.serializer(), CleanCopyConfig()))
    }
    var queueCfg by remember {
        mutableStateOf(NativeModules.decodeOr(bot.moduleConfigJson, QueuePosterConfig.serializer(), QueuePosterConfig()))
    }
    var keywordCfg by remember {
        mutableStateOf(NativeModules.decodeOr(bot.moduleConfigJson, KeywordResponderConfig.serializer(), KeywordResponderConfig()))
    }

    var fwdCfg by remember {
        val defaults = if (bot.engine == BotEngineType.SAVED_MESSAGES_SHARER) {
            ForwarderConfig(
                sources = listOf("me"),
                documentsOnly = true,
                mediaOnly = true,
                dropAuthor = true
            )
        } else {
            ForwarderConfig()
        }
        val decoded = if (isNew && bot.moduleConfigJson == "{}") {
            defaults
        } else {
            NativeModules.decodeOr(bot.moduleConfigJson, ForwarderConfig.serializer(), defaults)
        }
        mutableStateOf(
            if (bot.engine == BotEngineType.SAVED_MESSAGES_SHARER && decoded.sources.isEmpty()) {
                decoded.copy(sources = listOf("me"))
            } else {
                decoded
            }
        )
    }
    val fwdAccounts = remember { ConfigStore(ctx).loadConfig().accounts }

    var scriptName by remember { mutableStateOf(bot.pythonScriptFileName.orEmpty()) }
    var envText by remember {
        mutableStateOf(bot.envVars.entries.joinToString("\n") { (k, v) -> "$k=$v" })
    }
    var showSecrets by remember { mutableStateOf(false) }

    fun displayName(uri: Uri): String? {
        val name = uri.lastPathSegment
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: name
        }.getOrNull()
    }

    val scriptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.importScript(bot, uri, displayName(uri))
            scriptName = displayName(uri) ?: "script.py"
        }
    }
    val helperPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importHelper(bot, uri, displayName(uri))
    }
    val envPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.readEnvFile(uri) { parsed ->
                val merged = (vm.parseEnvText(envText) + parsed)
                envText = merged.entries.joinToString("\n") { (k, v) -> "$k=$v" }
            }
        }
    }

    val importMessage by vm.importMessage.collectAsState()
    LaunchedEffect(importMessage) {
        importMessage?.let {
            Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show()
            vm.clearImportMessage()
        }
    }

    val save = {
        val updated = when (bot.engine) {
            BotEngineType.PYTHON_SCRIPT -> bot.copy(
                name = name.trim().ifBlank { "Python Bot" },
                botToken = token.trim(),
                envVars = vm.parseEnvText(envText),
                pythonScriptFileName = scriptName.ifBlank { null },
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart,
                runWindow = runWindow
            )
            BotEngineType.ACCOUNT_FORWARDER -> bot.copy(
                name = name.trim().ifBlank { "Channel Forwarder" },
                botToken = "",
                moduleConfigJson = NativeModules.encode(ForwarderConfig.serializer(), fwdCfg),
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart,
                runWindow = runWindow
            )
            BotEngineType.SAVED_MESSAGES_SHARER -> bot.copy(
                name = name.trim().ifBlank { "Saved Messages Sharer" },
                botToken = "",
                moduleConfigJson = NativeModules.encode(
                    ForwarderConfig.serializer(),
                    fwdCfg.copy(sources = listOf("me"))
                ),
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart,
                runWindow = runWindow
            )
            BotEngineType.KOTLIN_NATIVE -> bot.copy(
                name = name.trim().ifBlank { moduleLabel(module) },
                botToken = token.trim(),
                nativeModule = module,
                moduleConfigJson = when (module) {
                    NativeModuleType.JOIN_APPROVER ->
                        NativeModules.encode(JoinApproverConfig.serializer(), joinCfg)
                    NativeModuleType.CLEAN_COPY ->
                        NativeModules.encode(CleanCopyConfig.serializer(), cleanCfg)
                    NativeModuleType.QUEUE_POSTER ->
                        NativeModules.encode(QueuePosterConfig.serializer(), queueCfg)
                    NativeModuleType.KEYWORD_RESPONDER ->
                        NativeModules.encode(KeywordResponderConfig.serializer(), keywordCfg)
                },
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart,
                runWindow = runWindow
            )
        }
        onSave(updated)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (isNew) {
                    when (bot.engine) {
                        BotEngineType.PYTHON_SCRIPT -> "Import Python Bot"
                        BotEngineType.ACCOUNT_FORWARDER -> "New Channel Forwarder"
                        BotEngineType.SAVED_MESSAGES_SHARER -> "New Saved Messages Sharer"
                        BotEngineType.KOTLIN_NATIVE -> "New Kotlin Bot"
                    }
                } else {
                    "Edit Bot"
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("Bot name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    when (bot.engine) {
                        BotEngineType.PYTHON_SCRIPT -> item {
                            PythonScriptEditorFields(
                                botId = bot.id,
                                scriptName = scriptName,
                                envText = envText,
                                onEnvTextChange = { envText = it },
                                showSecrets = showSecrets,
                                onToggleSecrets = { showSecrets = !showSecrets },
                                onPickScript = { scriptPicker.launch(arrayOf("*/*")) },
                                onPickHelper = { helperPicker.launch(arrayOf("*/*")) },
                                onPickEnv = { envPicker.launch(arrayOf("*/*")) },
                                token = token,
                                onTokenChange = { token = it }
                            )
                        }
                        BotEngineType.ACCOUNT_FORWARDER -> item {
                            ForwarderEditorFields(fwdAccounts, fwdCfg) { fwdCfg = it }
                        }
                        BotEngineType.SAVED_MESSAGES_SHARER -> item {
                            SavedMessagesSharerEditorFields(fwdAccounts, fwdCfg) { fwdCfg = it }
                        }
                        BotEngineType.KOTLIN_NATIVE -> item {
                            NativeBotEditorFields(
                                module = module,
                                onModuleChange = { module = it },
                                token = token,
                                onTokenChange = { token = it; vm.clearTokenTest() },
                                tokenTest = tokenTest,
                                onTestToken = { vm.testToken(token) },
                                joinCfg = joinCfg,
                                onJoinCfgChange = { joinCfg = it },
                                cleanCfg = cleanCfg,
                                onCleanCfgChange = { cleanCfg = it },
                                queueCfg = queueCfg,
                                onQueueCfgChange = { queueCfg = it },
                                keywordCfg = keywordCfg,
                                onKeywordCfgChange = { keywordCfg = it }
                            )
                        }
                    }

                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-start on boot", modifier = Modifier.weight(1f))
                            Switch(checked = autoStart, onCheckedChange = { autoStart = it })
                        }
                    }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-restart on crash", modifier = Modifier.weight(1f))
                            Switch(checked = autoRestart, onCheckedChange = { autoRestart = it })
                        }
                    }
                    item {
                        OutlinedTextField(
                            value = runWindow,
                            onValueChange = { runWindow = it.trim() },
                            label = { Text("Run only between (HH:MM-HH:MM)") },
                            placeholder = { Text("08:00-23:00") },
                            isError = !RunWindow.isValidOrBlank(runWindow),
                            supportingText = {
                                Text(
                                    if (RunWindow.isValidOrBlank(runWindow)) {
                                        "Blank = always on. Starts and stops the bot daily; e.g. 22:00-06:00 runs overnight."
                                    } else {
                                        "Use 24-hour HH:MM-HH:MM, start and end different"
                                    }
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item { Spacer(Modifier.height(4.dp)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = save, enabled = RunWindow.isValidOrBlank(runWindow)) { Text(if (isNew) "Add" else "Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
internal fun KeywordRuleEditor(
    rule: KeywordRule,
    onChange: (KeywordRule) -> Unit,
    onRemove: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = rule.pattern,
                onValueChange = { onChange(rule.copy(pattern = it)) },
                label = { Text("Keyword or regex") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = rule.replyText,
                onValueChange = { onChange(rule.copy(replyText = it)) },
                label = { Text("Reply text") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = rule.isRegex,
                    onClick = { onChange(rule.copy(isRegex = !rule.isRegex)) },
                    label = { Text("Regex") }
                )
                Spacer(Modifier.size(8.dp))
                IntField(
                    value = rule.cooldownSec,
                    label = "Cooldown (s)",
                    modifier = Modifier.weight(1f),
                    onValue = { onChange(rule.copy(cooldownSec = it)) }
                )
                IconButton(onClick = onRemove) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove rule")
                }
            }
        }
    }
}

@Composable
private fun IntField(
    value: Int,
    label: String,
    modifier: Modifier = Modifier,
    onValue: (Int) -> Unit
) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { raw -> raw.filter { it.isDigit() }.take(7).toIntOrNull()?.let(onValue) },
        label = { Text(label) },
        singleLine = true,
        modifier = modifier.fillMaxWidth()
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BotLogDialog(vm: BotsViewModel, bot: BotConfig, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val logs by vm.logsFor(bot.id).collectAsState()
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    var filter by remember { mutableStateOf(LogLevelFilter.ALL) }
    var confirmClear by remember { mutableStateOf(false) }
    val shown = remember(logs, filter) { logs.filter { filter.matches(it.level) } }
    val formatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val botName = bot.name.ifBlank { "Bot" }

    LaunchedEffect(shown.size, follow) {
        if (follow && shown.isNotEmpty()) listState.scrollToItem(shown.size - 1)
    }

    fun shownText() = shown.joinToString("\n") { "${formatter.format(Date(it.timestampMs))} ${it.level} ${it.text}" }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$botName · Logs",
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = {
                    val saved = vm.logFileText(bot.id)
                    val body = saved.ifBlank { shownText() }
                    if (body.isBlank()) {
                        Toast.makeText(ctx, "No log to share yet", Toast.LENGTH_SHORT).show()
                    } else {
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_SUBJECT, "$botName log")
                            .putExtra(android.content.Intent.EXTRA_TEXT, body.takeLast(200_000))
                        ctx.startActivity(
                            android.content.Intent.createChooser(send, "Share log")
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Icon(Icons.Default.Share, contentDescription = "Share log") }
                IconButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("bot logs", shownText()))
                    Toast.makeText(ctx, "Copied ${shown.size} lines", Toast.LENGTH_SHORT).show()
                }) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy shown lines") }
                IconButton(onClick = { confirmClear = true }, enabled = logs.isNotEmpty()) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear log")
                }
            }
        },
        text = {
            Column(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LogLevelFilter.values().forEach { option ->
                        FilterChip(
                            selected = filter == option,
                            onClick = { filter = option },
                            label = { Text(option.label) }
                        )
                    }
                    FilterChip(
                        selected = follow,
                        onClick = { follow = !follow },
                        label = { Text("Follow") }
                    )
                }
                when {
                    logs.isEmpty() -> Text("No log lines yet.", style = MaterialTheme.typography.bodySmall)
                    shown.isEmpty() -> Text(
                        "No ${filter.label.lowercase()} in this log.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    else -> LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                        items(shown) { line ->
                            Text(
                                "${formatter.format(Date(line.timestampMs))} ${line.level} ${line.text}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = when (line.level) {
                                    "ERROR", "STDERR" -> MaterialTheme.colorScheme.error
                                    "WARN" -> MaterialTheme.colorScheme.tertiary
                                    "STDOUT" -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear log?") },
            text = { Text("This removes the lines shown here and the saved log file for $botName.") },
            confirmButton = {
                TextButton(onClick = { vm.clearLogs(bot.id); confirmClear = false }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }
}
