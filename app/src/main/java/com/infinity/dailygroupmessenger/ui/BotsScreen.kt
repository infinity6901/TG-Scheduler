package com.infinity.dailygroupmessenger.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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

private fun moduleLabel(module: NativeModuleType?): String = when (module) {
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
    var deletingBot by remember { mutableStateOf<BotConfig?>(null) }
    var logBot by remember { mutableStateOf<BotConfig?>(null) }

    // Recompute uptime every second while this screen is visible.
    var uptimeTick by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            uptimeTick += 1
        }
    }
    val nowMs = remember(uptimeTick) { System.currentTimeMillis() }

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
                        if (active) "Bot host running · $runningCount bot(s)" else "Bot host idle",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.startAll() }, enabled = bots.any { it.enabled }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Start All")
                        }
                        OutlinedButton(onClick = { vm.stopAll() }, enabled = active) { Text("Stop All") }
                    }
                    if (!batteryOk) {
                        AssistChip(
                            onClick = onFixBattery,
                            label = { Text("Battery optimization restricted — tap to fix") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(
                                labelColor = MaterialTheme.colorScheme.error
                            )
                        )
                    }
                    if (!notificationsOk) {
                        AssistChip(
                            onClick = onFixNotifications,
                            label = { Text("Notifications disabled — tap to enable") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(
                                labelColor = MaterialTheme.colorScheme.error
                            )
                        )
                    }
                    Text("Keep-Alive Heartbeat", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HeartbeatMode.values().forEach { mode ->
                            FilterChip(
                                selected = hostSettings.heartbeat == mode,
                                onClick = { vm.setHeartbeat(mode) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                    Text("CPU Wake-Lock", style = MaterialTheme.typography.labelLarge)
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
                    if (bots.isEmpty()) {
                        Text(
                            "No bots yet. Tap + to import a Python script or create a built-in Kotlin bot.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }

        items(bots, key = { it.id }) { bot ->
            val state = states[bot.id]
            val running = state?.status in setOf(
                BotStatus.STARTING, BotStatus.RUNNING, BotStatus.RECONNECTING, BotStatus.STOPPING
            )
            BotCard(
                bot = bot,
                status = state?.status ?: BotStatus.STOPPED,
                uptimeMs = state?.startedAtEpochMs?.let { nowMs - it },
                restarts = state?.restarts ?: 0,
                lastLogLine = state?.lastLogLine,
                lastError = state?.lastError,
                running = running,
                onToggle = { vm.toggleBot(bot, it) },
                onLogs = { logBot = bot },
                onEdit = { editorBot = bot; editorIsNew = false },
                onDelete = { deletingBot = bot }
            )
        }

        item { Spacer(Modifier.height(72.dp)) }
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
                        "Create Channel Forwarder" to "Forwards new channel posts as your logged-in account, e.g. into your queue poster bot."
                    ).forEach { (title, subtitle) ->
                        Card(
                            onClick = {
                                val engine = when {
                                    title.startsWith("Import") -> BotEngineType.PYTHON_SCRIPT
                                    title.contains("Forwarder") -> BotEngineType.ACCOUNT_FORWARDER
                                    else -> BotEngineType.KOTLIN_NATIVE
                                }
                                showEngineChoice = false
                                editorBot = BotConfig(name = "", engine = engine)
                                editorIsNew = true
                            }
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text(title, fontWeight = FontWeight.SemiBold)
                                Text(subtitle, style = MaterialTheme.typography.bodySmall)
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

@Composable
private fun BotCard(
    bot: BotConfig,
    status: String,
    uptimeMs: Long?,
    restarts: Int,
    lastLogLine: String?,
    lastError: String?,
    running: Boolean,
    onToggle: (Boolean) -> Unit,
    onLogs: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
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
                uptimeMs?.let {
                    Text(formatUptime(it), style = MaterialTheme.typography.bodySmall)
                }
                if (restarts > 0) {
                    Text(
                        "$restarts auto-restart${if (restarts == 1) "" else "s"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                if (!bot.enabled) {
                    Text("disabled", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (lastError != null && status == BotStatus.ERROR) {
                Text(
                    lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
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
                    Icon(Icons.Default.History, contentDescription = "Logs")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete")
                }
                Spacer(Modifier.weight(1f))
                Text(bot.id.take(8), style = MaterialTheme.typography.labelSmall)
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
    AssistChip(
        onClick = {},
        label = { Text(status.lowercase().replaceFirstChar { it.uppercase() }) },
        colors = AssistChipDefaults.assistChipColors(labelColor = color)
    )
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
        mutableStateOf(NativeModules.decodeOr(bot.moduleConfigJson, ForwarderConfig.serializer(), ForwarderConfig()))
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
                botToken = "",
                envVars = vm.parseEnvText(envText),
                pythonScriptFileName = scriptName.ifBlank { null },
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart
            )
            BotEngineType.ACCOUNT_FORWARDER -> bot.copy(
                name = name.trim().ifBlank { "Channel Forwarder" },
                botToken = "",
                moduleConfigJson = NativeModules.encode(ForwarderConfig.serializer(), fwdCfg),
                autoStartOnBoot = autoStart,
                autoRestartOnCrash = autoRestart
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
                autoRestartOnCrash = autoRestart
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

                    if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
                        item {
                            Text(
                                "Python runs in a separate companion app with no Android permissions, so it cannot " +
                                    "read scheduler app files. Bots running together share the companion process " +
                                    "and workspace; only run scripts you trust together. Use BOT_DATA_DIR for files " +
                                    "or SQLite and bot_runtime.http_request() for HTTPS. The companion cannot " +
                                    "use the network directly. print()/logging appear in the log console; call " +
                                    "bot_runtime.should_stop() in long loops for a clean stop.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Script: ${scriptName.ifBlank { "none" }}")
                                    Text(
                                        "Imported files land in filesDir/bots/${bot.id.take(8)}…/script.py",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(onClick = { scriptPicker.launch(arrayOf("*/*")) }) {
                                    Text("Import .py")
                                }
                            }
                        }
                        item {
                            OutlinedButton(onClick = { helperPicker.launch(arrayOf("*/*")) }) {
                                Text("Import helper into extra/")
                            }
                        }
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Environment", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                TextButton(onClick = { showSecrets = !showSecrets }) {
                                    Text(if (showSecrets) "Hide secrets" else "Show secrets")
                                }
                            }
                        }
                        item {
                            OutlinedTextField(
                                value = envText,
                                onValueChange = { envText = it },
                                label = { Text("KEY=VALUE per line") },
                                minLines = 4,
                                maxLines = 8,
                                visualTransformation = if (showSecrets) VisualTransformation.None else PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item {
                            OutlinedButton(onClick = { envPicker.launch(arrayOf("*/*")) }) {
                                Text("Import .env file")
                            }
                        }
                    } else if (bot.engine == BotEngineType.ACCOUNT_FORWARDER) {
                        item {
                            Text(
                                "Runs as one of your logged-in accounts and forwards new posts of the source " +
                                    "channels (the account must have joined them) to the target. While a daily " +
                                    "send or login needs the account, the forwarder pauses and then catches up.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        item {
                            Text("Account", fontWeight = FontWeight.SemiBold)
                            if (fwdAccounts.isEmpty()) {
                                Text("No accounts yet: add and log in one in the Schedule tab.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        item {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                fwdAccounts.forEach { acc ->
                                    FilterChip(
                                        selected = fwdCfg.accountId == acc.id,
                                        onClick = { fwdCfg = fwdCfg.copy(accountId = acc.id) },
                                        label = { Text(acc.name.ifBlank { acc.id.take(6) } + if (acc.authorized) "" else " (not logged in)") }
                                    )
                                }
                            }
                        }
                        item {
                            OutlinedTextField(
                                value = fwdCfg.sources.joinToString("\n"),
                                onValueChange = { raw ->
                                    fwdCfg = fwdCfg.copy(sources = raw.lines().map { it.trim() }.filter { it.isNotEmpty() })
                                },
                                label = { Text("Source channels (one per line: @name or id)") },
                                minLines = 2,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item {
                            OutlinedTextField(
                                value = fwdCfg.target,
                                onValueChange = { fwdCfg = fwdCfg.copy(target = it.trim()) },
                                label = { Text("Target (@your_queue_bot, @channel or id)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilterChip(selected = fwdCfg.mediaOnly, onClick = { fwdCfg = fwdCfg.copy(mediaOnly = !fwdCfg.mediaOnly) }, label = { Text("Media only") })
                                FilterChip(selected = fwdCfg.photosOnly, onClick = { fwdCfg = fwdCfg.copy(photosOnly = !fwdCfg.photosOnly) }, label = { Text("Photos only") })
                                FilterChip(selected = fwdCfg.skipForwards, onClick = { fwdCfg = fwdCfg.copy(skipForwards = !fwdCfg.skipForwards) }, label = { Text("Skip forwarded") })
                                FilterChip(selected = fwdCfg.skipLinks, onClick = { fwdCfg = fwdCfg.copy(skipLinks = !fwdCfg.skipLinks) }, label = { Text("Skip links") })
                                FilterChip(selected = fwdCfg.skipButtons, onClick = { fwdCfg = fwdCfg.copy(skipButtons = !fwdCfg.skipButtons) }, label = { Text("Skip buttons") })
                                FilterChip(selected = fwdCfg.dropAuthor, onClick = { fwdCfg = fwdCfg.copy(dropAuthor = !fwdCfg.dropAuthor) }, label = { Text("No forward header") })
                                FilterChip(selected = fwdCfg.dryRun, onClick = { fwdCfg = fwdCfg.copy(dryRun = !fwdCfg.dryRun) }, label = { Text("Dry run") })
                            }
                        }
                        item {
                            OutlinedTextField(
                                value = fwdCfg.skipWords.joinToString(", "),
                                onValueChange = { raw ->
                                    fwdCfg = fwdCfg.copy(skipWords = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                                },
                                label = { Text("Skip posts containing (comma separated)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                IntField(
                                    value = fwdCfg.forwardDelaySec,
                                    label = "Delay (s)",
                                    modifier = Modifier.weight(1f),
                                    onValue = { fwdCfg = fwdCfg.copy(forwardDelaySec = it.coerceIn(0, 600)) }
                                )
                                IntField(
                                    value = fwdCfg.backfillOnStart,
                                    label = "Backfill last N on start",
                                    modifier = Modifier.weight(1f),
                                    onValue = { fwdCfg = fwdCfg.copy(backfillOnStart = it.coerceIn(0, 500)) }
                                )
                            }
                        }
                    } else {
                        item {
                            Text("Module", fontWeight = FontWeight.SemiBold)
                        }
                        item {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                NativeModuleType.entries.forEach { candidate ->
                                    FilterChip(
                                        selected = module == candidate,
                                        onClick = { module = candidate },
                                        label = { Text(moduleLabel(candidate)) }
                                    )
                                }
                            }
                        }
                        item {
                            OutlinedTextField(
                                value = token,
                                onValueChange = { token = it; vm.clearTokenTest() },
                                label = { Text("Bot token (from @BotFather)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(onClick = { vm.testToken(token) }) { Text("Test Token") }
                                Spacer(Modifier.size(8.dp))
                                tokenTest?.let { result ->
                                    Text(
                                        result.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (result.ok) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            }
                        }
                        when (module) {
                            NativeModuleType.JOIN_APPROVER -> {
                                item {
                                    OutlinedTextField(
                                        value = joinCfg.targetChatIds.joinToString(", "),
                                        onValueChange = { raw ->
                                            joinCfg = joinCfg.copy(targetChatIds = splitIds(raw))
                                        },
                                        label = { Text("Chat IDs or @usernames (blank = all)") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = joinCfg.mode == JoinApproverConfig.MODE_APPROVE_ALL,
                                            onClick = { joinCfg = joinCfg.copy(mode = JoinApproverConfig.MODE_APPROVE_ALL) },
                                            label = { Text("Approve") }
                                        )
                                        FilterChip(
                                            selected = joinCfg.mode == JoinApproverConfig.MODE_DECLINE_ALL,
                                            onClick = { joinCfg = joinCfg.copy(mode = JoinApproverConfig.MODE_DECLINE_ALL) },
                                            label = { Text("Decline") }
                                        )
                                    }
                                }
                                item {
                                    IntField(
                                        value = joinCfg.delaySec,
                                        label = "Delay before action (seconds)",
                                        onValue = { joinCfg = joinCfg.copy(delaySec = it) }
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = joinCfg.welcomeDmText,
                                        onValueChange = { joinCfg = joinCfg.copy(welcomeDmText = it) },
                                        label = { Text("Welcome DM text (optional)") },
                                        minLines = 2,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                            NativeModuleType.CLEAN_COPY -> {
                                item {
                                    OutlinedTextField(
                                        value = cleanCfg.sourceChatIds.joinToString(", "),
                                        onValueChange = { cleanCfg = cleanCfg.copy(sourceChatIds = splitIds(it)) },
                                        label = { Text("Source chat IDs/@usernames (blank = all)") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = cleanCfg.destChatId,
                                        onValueChange = { cleanCfg = cleanCfg.copy(destChatId = it.trim()) },
                                        label = { Text("Destination chat ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = cleanCfg.requiredHashtags.joinToString(", "),
                                        onValueChange = { cleanCfg = cleanCfg.copy(requiredHashtags = splitIds(it)) },
                                        label = { Text("Required hashtags (all must match)") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = cleanCfg.blockedWords.joinToString(", "),
                                        onValueChange = { cleanCfg = cleanCfg.copy(blockedWords = splitIds(it)) },
                                        label = { Text("Blocked words") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = cleanCfg.footerText,
                                        onValueChange = { cleanCfg = cleanCfg.copy(footerText = it) },
                                        label = { Text("Footer appended to captions") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Strip original caption", modifier = Modifier.weight(1f))
                                        Switch(
                                            checked = cleanCfg.stripCaption,
                                            onCheckedChange = { cleanCfg = cleanCfg.copy(stripCaption = it) }
                                        )
                                    }
                                }
                            }
                            NativeModuleType.QUEUE_POSTER -> {
                                item {
                                    OutlinedTextField(
                                        value = queueCfg.adminUserIds.joinToString(", "),
                                        onValueChange = { raw ->
                                            queueCfg = queueCfg.copy(
                                                adminUserIds = splitIds(raw).mapNotNull { it.toLongOrNull() }
                                            )
                                        },
                                        label = { Text("Admin user IDs (numeric)") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    OutlinedTextField(
                                        value = queueCfg.targetChatId,
                                        onValueChange = { queueCfg = queueCfg.copy(targetChatId = it.trim()) },
                                        label = { Text("Target chat ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        IntField(
                                            value = queueCfg.postsPerBatch,
                                            label = "Posts / batch",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(postsPerBatch = it) }
                                        )
                                        IntField(
                                            value = queueCfg.intervalHours,
                                            label = "Every (hours)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(intervalHours = it) }
                                        )
                                    }
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        IntField(
                                            value = queueCfg.quietHoursStart,
                                            label = "Quiet start (0-23)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(quietHoursStart = it.coerceIn(0, 23)) }
                                        )
                                        IntField(
                                            value = queueCfg.quietHoursEnd,
                                            label = "Quiet end (0-23)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(quietHoursEnd = it.coerceIn(0, 23)) }
                                        )
                                    }
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        IntField(
                                            value = queueCfg.intervalMinutes,
                                            label = "Every (min, 0 = hours)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(intervalMinutes = it.coerceIn(0, 1440)) }
                                        )
                                        IntField(
                                            value = queueCfg.randomMinMinutes,
                                            label = "Random min (min)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(randomMinMinutes = it.coerceIn(0, 1440)) }
                                        )
                                        IntField(
                                            value = queueCfg.randomMaxMinutes,
                                            label = "Random max (min)",
                                            modifier = Modifier.weight(1f),
                                            onValue = { queueCfg = queueCfg.copy(randomMaxMinutes = it.coerceIn(0, 1440)) }
                                        )
                                    }
                                }
                                item {
                                    OutlinedTextField(
                                        value = queueCfg.quietHours,
                                        onValueChange = { queueCfg = queueCfg.copy(quietHours = it.trim()) },
                                        label = { Text("Quiet hours HH:MM-HH:MM (blank = hours above, none = off)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf("tags", "full", "none").forEach { mode ->
                                            FilterChip(
                                                selected = queueCfg.captionMode == mode,
                                                onClick = { queueCfg = queueCfg.copy(captionMode = mode) },
                                                label = { Text("Caption: $mode") }
                                            )
                                        }
                                    }
                                }
                                item {
                                    OutlinedTextField(
                                        value = queueCfg.extraHashtags,
                                        onValueChange = { queueCfg = queueCfg.copy(extraHashtags = it) },
                                        label = { Text("Extra hashtags added to every post") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Shuffle queue order", modifier = Modifier.weight(1f))
                                        Switch(
                                            checked = queueCfg.shuffleQueue,
                                            onCheckedChange = { queueCfg = queueCfg.copy(shuffleQueue = it) }
                                        )
                                    }
                                }
                            }
                            NativeModuleType.KEYWORD_RESPONDER -> {
                                item {
                                    OutlinedTextField(
                                        value = keywordCfg.allowedChatIds.joinToString(", "),
                                        onValueChange = { keywordCfg = keywordCfg.copy(allowedChatIds = splitIds(it)) },
                                        label = { Text("Allowed chat IDs (blank = all)") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                itemsIndexed(keywordCfg.rules) { index, rule ->
                                    KeywordRuleEditor(
                                        rule = rule,
                                        onChange = { updated ->
                                            keywordCfg = keywordCfg.copy(
                                                rules = keywordCfg.rules.toMutableList().also { it[index] = updated }
                                            )
                                        },
                                        onRemove = {
                                            keywordCfg = keywordCfg.copy(
                                                rules = keywordCfg.rules.filterIndexed { i, _ -> i != index }
                                            )
                                        }
                                    )
                                }
                                item {
                                    OutlinedButton(onClick = {
                                        keywordCfg = keywordCfg.copy(rules = keywordCfg.rules + KeywordRule())
                                    }) { Text("Add keyword rule") }
                                }
                            }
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
                    item { Spacer(Modifier.height(4.dp)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = save) { Text(if (isNew) "Add" else "Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun KeywordRuleEditor(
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

private fun splitIds(raw: String): List<String> =
    raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

@Composable
private fun BotLogDialog(vm: BotsViewModel, bot: BotConfig, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val logs by vm.logsFor(bot.id).collectAsState()
    val listState = rememberLazyListState()
    var autoScroll by remember { mutableStateOf(true) }

    LaunchedEffect(logs.size, autoScroll) {
        if (autoScroll && logs.isNotEmpty()) {
            listState.scrollToItem(logs.size - 1)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${bot.name.ifBlank { "Bot" }} · Logs") },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-scroll", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = autoScroll, onCheckedChange = { autoScroll = it })
                }
                Spacer(Modifier.height(6.dp))
                if (logs.isEmpty()) {
                    Text("No log lines yet.", style = MaterialTheme.typography.bodySmall)
                } else {
                    val formatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
                    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                        items(logs) { line ->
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.clearLogs(bot.id) }) { Text("Clear") }
                OutlinedButton(onClick = {
                    val saved = vm.logFileText(bot.id)
                    val body = saved.ifBlank { logs.joinToString("\n") { "${it.level} ${it.text}" } }
                    if (body.isBlank()) {
                        Toast.makeText(ctx, "No log to share yet", Toast.LENGTH_SHORT).show()
                    } else {
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_SUBJECT, "${bot.name.ifBlank { "Bot" }} log")
                            .putExtra(android.content.Intent.EXTRA_TEXT, body.takeLast(200_000))
                        ctx.startActivity(android.content.Intent.createChooser(send, "Share log").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }) { Text("Share") }
                OutlinedButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = logs.joinToString("\n") { "${it.level} ${it.text}" }
                    cm.setPrimaryClip(ClipData.newPlainText("bot logs", text))
                    Toast.makeText(ctx, "Logs copied", Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Copy All")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
