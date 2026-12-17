package com.infinity.dailygroupmessenger.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.model.AccountState
import com.infinity.dailygroupmessenger.model.AppConfig
import com.infinity.dailygroupmessenger.model.LogEntry
import com.infinity.dailygroupmessenger.scheduler.ScheduleCalculator
import com.infinity.dailygroupmessenger.tdlib.AuthStep
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()
    private val botsVm: BotsViewModel by viewModels()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            DailyMessengerTheme {
                AppScreen(vm, botsVm)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refresh()
        botsVm.refresh()
    }
}

@Composable
private fun DailyMessengerTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(ctx)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !dark -> dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppScreen(vm: MainViewModel, botsVm: BotsViewModel) {
    val ctx = LocalContext.current
    val config by vm.config.collectAsState()
    val states by vm.states.collectAsState()
    val logs by vm.logs.collectAsState()
    val loginDialog by vm.loginDialog.collectAsState()
    val batteryOk by vm.batteryUnrestricted.collectAsState()
    val notificationsOk by vm.notificationsEnabled.collectAsState()
    val storeProblem by vm.storeProblem.collectAsState()

    var tab by rememberSaveable { mutableStateOf(2) }
    var showAddAccount by rememberSaveable { mutableStateOf(false) }
    var addBotRequested by rememberSaveable { mutableStateOf(false) }
    var editingAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var showImportDialog by rememberSaveable { mutableStateOf(false) }
    val editingAccount = config.accounts.firstOrNull { it.id == editingAccountId }
    val deletingAccount = config.accounts.firstOrNull { it.id == deletingAccountId }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Daily Group Messenger") },
                actions = {
                    IconButton(onClick = {
                        val cm = ctx.getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("config.json", vm.exportConfigJson()))
                        Toast.makeText(ctx, "Config JSON copied (API hashes redacted)", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Export JSON")
                    }
                    IconButton(onClick = { showImportDialog = true }) {
                        Icon(Icons.Default.Upload, contentDescription = "Import JSON")
                    }
                }
            )
        },
        floatingActionButton = {
            when (tab) {
                0 -> FloatingActionButton(onClick = { showAddAccount = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Add Account")
                }
                1 -> FloatingActionButton(onClick = { addBotRequested = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Add Bot")
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.Group, contentDescription = null) },
                    label = { Text("Accounts") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1; botsVm.refresh() },
                    icon = { Icon(Icons.Default.SmartToy, contentDescription = null) },
                    label = { Text("Bots") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Default.Schedule, contentDescription = null) },
                    label = { Text("Schedule") }
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3; vm.refresh() },
                    icon = { Icon(Icons.Default.History, contentDescription = null) },
                    label = { Text("Logs") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            storeProblem?.let { problem ->
                androidx.compose.material3.Surface(
                    color = androidx.compose.material3.MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(problem, color = androidx.compose.material3.MaterialTheme.colorScheme.onErrorContainer)
                        androidx.compose.material3.TextButton(onClick = { vm.acknowledgeStoreProblem() }) {
                            Text("Start with empty settings (the old file is kept)")
                        }
                    }
                }
            }
            when (tab) {
                0 -> AccountsTab(
                    config = config,
                    states = states,
                    onToggle = { id, en -> vm.toggleAccount(id, en) },
                    onLogin = { vm.startLogin(it) },
                    onEdit = { editingAccountId = it.id },
                    onRunNow = { vm.runNow(it) },
                    onDeleteRequest = { deletingAccountId = it.id },
                    onAdd = { showAddAccount = true }
                )
                1 -> BotsScreen(
                    vm = botsVm,
                    batteryOk = batteryOk,
                    onFixBattery = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                        }
                        runCatching { ctx.startActivity(intent) }
                    },
                    notificationsOk = notificationsOk,
                    onFixNotifications = {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                        }
                        runCatching { ctx.startActivity(intent) }
                    },
                    addRequested = addBotRequested,
                    onAddHandled = { addBotRequested = false }
                )
                2 -> ScheduleTab(config, states, vm)
                3 -> LogsTab(logs, onClear = { vm.clearLogs() }, onRefresh = { vm.refresh() })
            }
        }
    }

    if (showAddAccount) {
        var name by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddAccount = false },
            title = { Text("Add Telegram Account") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Label (e.g. Main, Alt 1)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.addAccount(name)
                    showAddAccount = false
                }) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { showAddAccount = false }) { Text("Cancel") }
            }
        )
    }

    editingAccount?.let { acc ->
        EditAccountDialog(
            account = acc,
            onSave = { updated ->
                vm.updateAccount(updated)
                editingAccountId = null
            },
            onDismiss = { editingAccountId = null }
        )
    }

    deletingAccount?.let { acc ->
        AlertDialog(
            onDismissRequest = { deletingAccountId = null },
            title = { Text("Delete ${acc.name}?") },
            text = {
                Text(
                    "This logs ${acc.name} out of Telegram (the device disappears from the account's active sessions), " +
                        "deletes the saved session and cancels its scheduled alarms."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        vm.deleteAccount(acc.id)
                        deletingAccountId = null
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deletingAccountId = null }) { Text("Cancel") }
            }
        )
    }

    if (showImportDialog) {
        var rawJson by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Import Config JSON") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Replaces the current configuration. Accounts missing from the JSON are removed; " +
                            "API hashes left blank keep their current values; imported accounts must log in again.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = rawJson,
                        onValueChange = { rawJson = it },
                        label = { Text("Paste exported JSON") },
                        minLines = 5,
                        maxLines = 8
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val ok = vm.importConfigJson(rawJson)
                    Toast.makeText(
                        ctx,
                        if (ok) "Config imported & rescheduled" else "Invalid JSON",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (ok) showImportDialog = false
                }) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("Cancel") }
            }
        )
    }

    loginDialog?.let { dlg ->
        LoginDialog(
            state = dlg,
            onSubmitPhone = { vm.submitPhone(it) },
            onSubmitCode = { vm.submitCode(it) },
            onSubmitPassword = { vm.submitPassword(it) },
            onDismiss = { vm.closeLoginDialog() }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleTab(
    config: AppConfig,
    states: Map<String, AccountState>,
    vm: MainViewModel
) {
    val ctx = LocalContext.current
    val exactOk by vm.exactAlarmsGranted.collectAsState()
    val batteryOk by vm.batteryUnrestricted.collectAsState()

    var apiId by rememberSaveable(config.defaultApiId) {
        mutableStateOf(if (config.defaultApiId == 0) "" else config.defaultApiId.toString())
    }
    var apiHash by rememberSaveable(config.defaultApiHash) { mutableStateOf(config.defaultApiHash) }
    // A secret: kept out of the saved-instance-state bundle (plain remember).
    var botApiToken by remember(config.bots.firstOrNull()?.token.orEmpty()) {
        mutableStateOf(config.bots.firstOrNull()?.token.orEmpty())
    }
    var windowStart by rememberSaveable(config.windowStart) { mutableStateOf(config.windowStart) }
    var windowEnd by rememberSaveable(config.windowEnd) { mutableStateOf(config.windowEnd) }
    var message by rememberSaveable(config.message) { mutableStateOf(config.message) }
    var groups by rememberSaveable(config.groups) { mutableStateOf(config.groups.joinToString("\n")) }
    var shuffleGroups by rememberSaveable(config.shuffleGroups) { mutableStateOf(config.shuffleGroups) }
    var minDelay by rememberSaveable(config.minDelayBetweenGroupsSec) { mutableStateOf(config.minDelayBetweenGroupsSec.toString()) }
    var maxDelay by rememberSaveable(config.maxDelayBetweenGroupsSec) { mutableStateOf(config.maxDelayBetweenGroupsSec.toString()) }

    val activeCount = config.accounts.count { it.enabled && it.authorized }
    val fmt = remember { DateTimeFormatter.ofPattern("MMM dd, HH:mm:ss") }
    val nextGlobal = states.values.mapNotNull { it.plannedEpochMs }.minOrNull()?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(fmt)
    } ?: "None"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ScheduleStatusCard(config, activeCount, nextGlobal, ctx, batteryOk, exactOk, vm::setPaused)

        ScheduleApiCard(
            apiId, { apiId = it.filter(Char::isDigit) }, apiHash, { apiHash = it },
            windowStart, { windowStart = it }, windowEnd, { windowEnd = it },
            minDelay, { minDelay = it.filter(Char::isDigit) }, maxDelay, { maxDelay = it.filter(Char::isDigit) },
            shuffleGroups, { shuffleGroups = it }
        )

        ScheduleBotTokenCard(botApiToken) { botApiToken = it }

        ScheduleMessageGroupsCard(message, { message = it }, groups, { groups = it })

        ScheduleSaveButton(ctx, vm, apiId, apiHash, windowStart, windowEnd, message, groups, shuffleGroups, minDelay, maxDelay, botApiToken)

        if (config.accounts.isNotEmpty()) UpcomingRunsCard(config.accounts, states, config.paused, fmt)
    }
}

@Composable
private fun AccountsTab(
    config: AppConfig,
    states: Map<String, AccountState>,
    onToggle: (String, Boolean) -> Unit,
    onLogin: (AccountConfig) -> Unit,
    onEdit: (AccountConfig) -> Unit,
    onRunNow: (String) -> Unit,
    onDeleteRequest: (AccountConfig) -> Unit,
    onAdd: () -> Unit
) {
    if (config.accounts.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                Icons.Default.Group,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text("No accounts yet", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "Add a Telegram account to send your daily message.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(onClick = onAdd) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("Add account")
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(config.accounts, key = { it.id }) { acc ->
            AccountCard(
                acc = acc,
                state = states[acc.id],
                onToggle = { onToggle(acc.id, it) },
                onLogin = { onLogin(acc) },
                onEdit = { onEdit(acc) },
                onRunNow = { onRunNow(acc.id) },
                onDelete = { onDeleteRequest(acc) }
            )
        }
        item { Spacer(modifier = Modifier.height(72.dp)) }
    }
}

@Composable
private fun ScheduleApiCard(
    apiId: String,
    onApiIdChange: (String) -> Unit,
    apiHash: String,
    onApiHashChange: (String) -> Unit,
    windowStart: String,
    onWindowStartChange: (String) -> Unit,
    windowEnd: String,
    onWindowEndChange: (String) -> Unit,
    minDelay: String,
    onMinDelayChange: (String) -> Unit,
    maxDelay: String,
    onMaxDelayChange: (String) -> Unit,
    shuffleGroups: Boolean,
    onShuffleChange: (Boolean) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Telegram API & Daily Window", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = apiId, onValueChange = onApiIdChange, label = { Text("API ID") }, modifier = Modifier.weight(1f), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(value = apiHash, onValueChange = onApiHashChange, label = { Text("API Hash") }, modifier = Modifier.weight(1.4f), singleLine = true, visualTransformation = PasswordVisualTransformation())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = windowStart, onValueChange = onWindowStartChange, label = { Text("Start (HH:MM)") }, isError = !ScheduleCalculator.isValidStartTime(windowStart), supportingText = if (!ScheduleCalculator.isValidStartTime(windowStart)) ({ Text("Use 24-hour HH:MM") }) else null, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(value = windowEnd, onValueChange = onWindowEndChange, label = { Text("End (HH:MM)") }, isError = !ScheduleCalculator.isValidTime(windowEnd), supportingText = if (!ScheduleCalculator.isValidTime(windowEnd)) ({ Text("Use 24-hour HH:MM") }) else null, modifier = Modifier.weight(1f), singleLine = true)
            }
            val delaysOk = ScheduleFormValidation.delaysValid(minDelay, maxDelay)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = minDelay, onValueChange = onMinDelayChange, label = { Text("Min delay (s)") },
                    isError = !delaysOk, modifier = Modifier.weight(1f), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                OutlinedTextField(
                    value = maxDelay, onValueChange = onMaxDelayChange, label = { Text("Max delay (s)") },
                    isError = !delaysOk,
                    supportingText = if (!delaysOk) ({ Text("Must be at least the minimum") }) else null,
                    modifier = Modifier.weight(1f), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Shuffle group order each run", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = shuffleGroups, onCheckedChange = onShuffleChange)
            }
        }
    }
}

@Composable
private fun ScheduleBotTokenCard(token: String, onTokenChange: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Bot API Token", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Stored in this device's app config. It is not compiled into the APK.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(value = token, onValueChange = onTokenChange, label = { Text("Token from @BotFather") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ScheduleMessageGroupsCard(message: String, onMessageChange: (String) -> Unit, groups: String, onGroupsChange: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Default Message & Groups", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(value = message, onValueChange = onMessageChange, label = { Text("Message (supports {date}, {day})") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
            OutlinedTextField(value = groups, onValueChange = onGroupsChange, label = { Text("Groups (one @username or -100... ID per line)") }, modifier = Modifier.fillMaxWidth(), minLines = 4)
        }
    }
}

@Composable
private fun ScheduleSaveButton(
    context: android.content.Context,
    viewModel: MainViewModel,
    apiId: String,
    apiHash: String,
    windowStart: String,
    windowEnd: String,
    message: String,
    groups: String,
    shuffleGroups: Boolean,
    minDelay: String,
    maxDelay: String,
    botApiToken: String
) {
    Button(
        modifier = Modifier.fillMaxWidth(),
        enabled = ScheduleCalculator.isValidStartTime(windowStart) && ScheduleCalculator.isValidTime(windowEnd) &&
            ScheduleFormValidation.delaysValid(minDelay, maxDelay),
        onClick = {
            viewModel.saveSettingsAndReschedule(
                ScheduleSettings(
                    apiId = apiId.toIntOrNull() ?: 0,
                    apiHash = apiHash,
                    windowStart = windowStart,
                    windowEnd = windowEnd,
                    message = message,
                    groupsText = groups,
                    shuffleGroups = shuffleGroups,
                    minDelaySec = minDelay.toIntOrNull() ?: 3,
                    maxDelaySec = maxDelay.toIntOrNull() ?: 8,
                    dailyBotToken = botApiToken
                )
            )
            Toast.makeText(context, "Saved & randomized schedules", Toast.LENGTH_SHORT).show()
        }
    ) { Text("Save & Randomize Schedule") }
}

@Composable
private fun UpcomingRunsCard(accounts: List<AccountConfig>, states: Map<String, AccountState>, paused: Boolean, formatter: DateTimeFormatter) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Upcoming runs", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            accounts.forEach { account ->
                val nextText = states[account.id]?.plannedEpochMs?.let {
                    Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(formatter)
                } ?: if (paused) "Paused" else "Not scheduled"
                Text("• ${account.name}: $nextText", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleStatusCard(
    config: AppConfig,
    activeCount: Int,
    nextGlobal: String,
    context: android.content.Context,
    batteryOk: Boolean,
    exactOk: Boolean,
    onPausedChange: (Boolean) -> Unit
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (config.paused) MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.primaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(if (config.paused) "Scheduler Paused" else "Scheduler Active", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("$activeCount/${config.accounts.size} ready • Next: $nextGlobal", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = !config.paused, onCheckedChange = { onPausedChange(!it) })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PermissionChip(
                    granted = batteryOk,
                    grantedLabel = "Battery OK",
                    deniedLabel = "Fix Battery",
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        runCatching { context.startActivity(intent) }
                    }
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PermissionChip(
                        granted = exactOk,
                        grantedLabel = "Exact Alarms OK",
                        deniedLabel = "Allow Exact Alarms",
                        onClick = {
                            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            runCatching { context.startActivity(intent) }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionChip(granted: Boolean, grantedLabel: String, deniedLabel: String, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Text(if (granted) grantedLabel else deniedLabel) },
        leadingIcon = {
            Icon(
                if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountCard(
    acc: AccountConfig,
    state: AccountState?,
    onToggle: (Boolean) -> Unit,
    onLogin: () -> Unit,
    onEdit: () -> Unit,
    onRunNow: () -> Unit,
    onDelete: () -> Unit
) {
    val fmt = remember { DateTimeFormatter.ofPattern("MMM dd, HH:mm:ss") }
    val nextRun = state?.plannedEpochMs?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(fmt)
    } ?: "—"

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AccountCardHeader(acc, onToggle)
            AccountOverrideBadges(acc)
            Text("Next run: $nextRun", style = MaterialTheme.typography.bodySmall)
            AccountLastSent(state)
            AccountCardActions(acc.authorized, onLogin, onRunNow, onEdit, onDelete)
        }
    }
}

@Composable
private fun AccountCardHeader(account: AccountConfig, onToggle: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(account.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            val statusColor = if (account.authorized) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).background(statusColor, CircleShape))
                Text(
                    if (account.authorized) "Ready • ${account.displayUser}" else "Not logged in",
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor
                )
            }
        }
        Switch(checked = account.enabled, onCheckedChange = onToggle)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountOverrideBadges(account: AccountConfig) {
    val badges = buildList {
        if (!account.windowStartOverride.isNullOrBlank() || !account.windowEndOverride.isNullOrBlank()) add("Custom Window")
        if (!account.messageOverride.isNullOrBlank()) add("Custom Message")
        if (!account.groupsOverride.isNullOrEmpty()) add("${account.groupsOverride.size} Custom Groups")
        if (account.apiId != 0) add("Custom API")
        account.shuffleGroupsOverride?.let { add(if (it) "Shuffle On" else "Shuffle Off") }
    }
    if (badges.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            badges.forEach { badge ->
                Text(
                    badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(50))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun AccountLastSent(state: AccountState?) {
    state?.lastSentDay?.let { day ->
        Text(
            "Last run ($day): ${state.lastSentOk} sent, ${state.lastSentFailed} failed",
            style = MaterialTheme.typography.bodySmall,
            color = if (state.lastSentFailed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AccountCardActions(
    authorized: Boolean,
    onLogin: () -> Unit,
    onRunNow: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (authorized) {
            OutlinedButton(onClick = onLogin) {
                Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Re-login")
            }
        } else {
            Button(onClick = onLogin) {
                Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Log in")
            }
        }
        if (authorized) {
            OutlinedButton(onClick = onRunNow) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Run now")
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = "Edit Overrides") }
        IconButton(onClick = onDelete) {
            Icon(Icons.Default.Delete, contentDescription = "Delete account", tint = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun EditAccountDialog(
    account: AccountConfig,
    onSave: (AccountConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var name by rememberSaveable(account.id) { mutableStateOf(account.name) }
    var apiId by rememberSaveable(account.id) { mutableStateOf(if (account.apiId == 0) "" else account.apiId.toString()) }
    var apiHash by rememberSaveable(account.id) { mutableStateOf(account.apiHash) }
    var winStart by rememberSaveable(account.id) { mutableStateOf(account.windowStartOverride ?: "") }
    var winEnd by rememberSaveable(account.id) { mutableStateOf(account.windowEndOverride ?: "") }
    var msg by rememberSaveable(account.id) { mutableStateOf(account.messageOverride ?: "") }
    var groups by rememberSaveable(account.id) { mutableStateOf(account.groupsOverride?.joinToString("\n") ?: "") }
    // 0 = inherit global setting, 1 = always shuffle, 2 = never shuffle
    var shuffleMode by rememberSaveable(account.id) {
        mutableStateOf(
            when (account.shuffleGroupsOverride) {
                null -> 0
                true -> 1
                false -> 2
            }
        )
    }

    val startInvalid = winStart.isNotBlank() && !ScheduleCalculator.isValidStartTime(winStart)
    val endInvalid = winEnd.isNotBlank() && !ScheduleCalculator.isValidTime(winEnd)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit: ${account.name}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Leave override fields blank to inherit global settings.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Account Name") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = apiId,
                        onValueChange = { apiId = it.filter(Char::isDigit) },
                        label = { Text("API ID") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = apiHash,
                        onValueChange = { apiHash = it },
                        label = { Text("API Hash") },
                        modifier = Modifier.weight(1.3f),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = winStart,
                        onValueChange = { winStart = it },
                        label = { Text("Start HH:MM") },
                        isError = startInvalid,
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = winEnd,
                        onValueChange = { winEnd = it },
                        label = { Text("End HH:MM") },
                        isError = endInvalid,
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                }
                OutlinedTextField(
                    value = msg,
                    onValueChange = { msg = it },
                    label = { Text("Custom Message Override") },
                    minLines = 2
                )
                OutlinedTextField(
                    value = groups,
                    onValueChange = { groups = it },
                    label = { Text("Custom Groups Override (1/line)") },
                    minLines = 3
                )
                Text("Group order", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Inherit", "Shuffle", "Keep order").forEachIndexed { index, label ->
                        FilterChip(
                            selected = shuffleMode == index,
                            onClick = { shuffleMode = index },
                            label = { Text(label) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !startInvalid && !endInvalid,
                onClick = {
                    val parsedGroups = groups.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    onSave(
                        account.copy(
                            name = name.trim().ifEmpty { account.name },
                            apiId = apiId.toIntOrNull() ?: 0,
                            apiHash = apiHash.trim(),
                            windowStartOverride = winStart.trim().ifEmpty { null },
                            windowEndOverride = winEnd.trim().ifEmpty { null },
                            messageOverride = msg.ifBlank { null },
                            groupsOverride = parsedGroups.ifEmpty { null },
                            shuffleGroupsOverride = when (shuffleMode) {
                                1 -> true
                                2 -> false
                                else -> null
                            }
                        )
                    )
                }
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

// Tighter than the Material default (24dp) so "Refresh" never wraps mid-word on narrow screens.
private val LogButtonPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

@Composable
private fun LogsTab(
    logs: List<LogEntry>,
    onClear: () -> Unit,
    onRefresh: () -> Unit
) {
    val ctx = LocalContext.current
    val fmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss") }
    var filter by remember { mutableStateOf("ALL") }
    val filtered = remember(logs, filter) {
        if (filter == "ALL") logs else logs.filter { it.level.equals(filter, ignoreCase = true) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf("ALL", "INFO", "WARN", "ERROR").forEach { lvl ->
                FilterChip(
                    selected = filter == lvl,
                    onClick = { filter = lvl },
                    label = { Text(lvl) }
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier.weight(1f),
                contentPadding = LogButtonPadding
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Refresh", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = {
                    val text = filtered.joinToString("\n") { e ->
                        val ts = Instant.ofEpochMilli(e.timestampMs).atZone(ZoneId.systemDefault()).format(fmt)
                        "[$ts] [${e.level}] [${e.accountName}] ${e.text}"
                    }
                    ctx.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("logs", text))
                    Toast.makeText(ctx, "Logs copied", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
                contentPadding = LogButtonPadding
            ) { Text("Copy", maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = onClear,
                modifier = Modifier.weight(1f),
                contentPadding = LogButtonPadding
            ) { Text("Clear", maxLines = 1, softWrap = false) }
        }

        if (filtered.isEmpty()) {
            Text(
                if (logs.isEmpty()) "No log entries yet." else "No $filter entries.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered) { entry ->
                val ts = Instant.ofEpochMilli(entry.timestampMs).atZone(ZoneId.systemDefault()).format(fmt)
                val color = when (entry.level) {
                    "ERROR" -> MaterialTheme.colorScheme.error
                    "WARN" -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Text(
                    "[$ts] [${entry.level}] [${entry.accountName}] ${entry.text}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = color
                )
            }
        }
    }
}

@Composable
private fun LoginDialog(
    state: LoginDialogState,
    onSubmitPhone: (String) -> Unit,
    onSubmitCode: (String) -> Unit,
    onSubmitPassword: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember(state.step) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Login: ${state.account.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (val s = state.step) {
                    AuthStep.Idle, AuthStep.Connecting -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                            Text("Connecting to Telegram...")
                        }
                    }
                    AuthStep.NeedPhone -> {
                        Text("Enter your phone number with country code.")
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            label = { Text("Phone number") },
                            placeholder = { Text("+91 98765 43210") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (input.isNotBlank()) onSubmitPhone(input.trim()) })
                        )
                    }
                    AuthStep.NeedCode -> {
                        Text("Enter the verification code Telegram sent you.")
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it.filter(Char::isDigit).take(8) },
                            label = { Text("Verification code") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (input.isNotBlank()) onSubmitCode(input) })
                        )
                    }
                    is AuthStep.NeedPassword -> {
                        Text("Enter your two-step verification password.")
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            label = { Text("Password") },
                            supportingText = if (s.hint.isNotBlank()) ({ Text("Hint: ${s.hint}") }) else null,
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (input.isNotEmpty()) onSubmitPassword(input) })
                        )
                    }
                    is AuthStep.Ready -> Text("Logged in as ${s.displayName}")
                    is AuthStep.Error -> Text("Error: ${s.message}", color = MaterialTheme.colorScheme.error)
                }
                state.errorText?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            when (state.step) {
                AuthStep.NeedPhone -> Button(onClick = { onSubmitPhone(input.trim()) }, enabled = input.isNotBlank()) { Text("Send code") }
                AuthStep.NeedCode -> Button(onClick = { onSubmitCode(input) }, enabled = input.isNotBlank()) { Text("Verify") }
                is AuthStep.NeedPassword -> Button(onClick = { onSubmitPassword(input) }, enabled = input.isNotEmpty()) { Text("Submit") }
                else -> {}
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
