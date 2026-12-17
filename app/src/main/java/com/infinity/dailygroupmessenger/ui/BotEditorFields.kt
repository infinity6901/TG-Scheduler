package com.infinity.dailygroupmessenger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderConfig
import com.infinity.dailygroupmessenger.bot.model.CleanCopyConfig
import com.infinity.dailygroupmessenger.bot.model.JoinApproverConfig
import com.infinity.dailygroupmessenger.bot.model.KeywordResponderConfig
import com.infinity.dailygroupmessenger.bot.model.KeywordRule
import com.infinity.dailygroupmessenger.bot.model.NativeModuleType
import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig

@Composable
internal fun PythonScriptEditorFields(
    botId: String,
    scriptName: String,
    envText: String,
    onEnvTextChange: (String) -> Unit,
    showSecrets: Boolean,
    onToggleSecrets: () -> Unit,
    onPickScript: () -> Unit,
    onPickHelper: () -> Unit,
    onPickEnv: () -> Unit,
    token: String = "",
    onTokenChange: (String) -> Unit = {}
) {
    Text(
        "Python runs in a separate companion app with no Android permissions, so it cannot read scheduler app files. " +
            "Each bot runs in its own CPython process (fault isolation only — bots still share the companion UID " +
            "and workspace); only run scripts you trust together. " +
            "Use BOT_DATA_DIR for files or SQLite and bot_runtime.http_request() for HTTPS, or bot_runtime.telegram() " +
            "for Bot API calls: the host resolves the token, so BOT_TOKEN is not injected into the runtime. " +
            "The companion cannot use the network directly. print()/logging appear in the log console; " +
            "call bot_runtime.should_stop() in long loops for a clean stop.",
        style = MaterialTheme.typography.bodySmall
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Script: ${scriptName.ifBlank { "none" }}")
            Text(
                "Imported files land in filesDir/bots/${botId.take(8)}…/script.py",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedButton(onClick = onPickScript) { Text("Import .py") }
    }
    OutlinedButton(onClick = onPickHelper) { Text("Import helper into extra/") }
    OutlinedTextField(
        value = token,
        onValueChange = onTokenChange,
        label = { Text("Bot token (optional, enables bot_runtime.telegram)") },
        supportingText = { Text("Stays in the scheduler app; never copied into the Python runtime.") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth()
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Environment", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        TextButton(onClick = onToggleSecrets) { Text(if (showSecrets) "Hide secrets" else "Show secrets") }
    }
    OutlinedTextField(
        value = envText,
        onValueChange = onEnvTextChange,
        label = { Text("KEY=VALUE per line") },
        minLines = 4,
        maxLines = 8,
        visualTransformation = if (showSecrets) VisualTransformation.None else PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedButton(onClick = onPickEnv) { Text("Import .env file") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueuePosterFields(config: QueuePosterConfig, onChange: (QueuePosterConfig) -> Unit) {
    ListTextField(
        values = config.adminUserIds.map(Long::toString),
        onValues = { onChange(config.copy(adminUserIds = it.mapNotNull(String::toLongOrNull))) },
        label = "Admin user IDs (numeric)",
        splitOnSpaces = true
    )
    OutlinedTextField(
        value = config.targetChatId, onValueChange = { onChange(config.copy(targetChatId = it.trim())) },
        label = { Text("Target chat ID or @channel") }, singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    ListTextField(
        values = config.extraTargetChatIds,
        onValues = { onChange(config.copy(extraTargetChatIds = it)) },
        label = "Also post to (optional)",
        hint = "More chats, one per line or separated by commas",
        splitOnSpaces = true
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.postsPerBatch, "Posts per batch", Modifier.weight(1f)) { onChange(config.copy(postsPerBatch = it)) }
        IntField(config.intervalHours, "Every (hours)", Modifier.weight(1f)) { onChange(config.copy(intervalHours = it)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.quietHoursStart, "Quiet from (0-23)", Modifier.weight(1f)) { onChange(config.copy(quietHoursStart = it.coerceIn(0, 23))) }
        IntField(config.quietHoursEnd, "Quiet to (0-23)", Modifier.weight(1f)) { onChange(config.copy(quietHoursEnd = it.coerceIn(0, 23))) }
    }
    IntField(config.intervalMinutes, "Every (minutes)") { onChange(config.copy(intervalMinutes = it.coerceIn(0, 1440))) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.randomMinMinutes, "Random min (m)", Modifier.weight(1f)) { onChange(config.copy(randomMinMinutes = it.coerceIn(0, 1440))) }
        IntField(config.randomMaxMinutes, "Random max (m)", Modifier.weight(1f)) { onChange(config.copy(randomMaxMinutes = it.coerceIn(0, 1440))) }
    }
    Text(
        "Minutes override the hours above when \"Every (minutes)\" is not 0.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    OutlinedTextField(
        value = config.quietHours, onValueChange = { onChange(config.copy(quietHours = it.trim())) },
        label = { Text("Quiet hours (HH:MM-HH:MM)") },
        supportingText = { Text("Blank = use the hours above, \"none\" = off") },
        singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    Text("Caption", fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("tags", "full", "none").forEach { mode ->
            FilterChip(selected = config.captionMode == mode, onClick = { onChange(config.copy(captionMode = mode)) }, label = { Text(mode.replaceFirstChar { it.uppercase() }) })
        }
    }
    OutlinedTextField(
        value = config.extraHashtags, onValueChange = { onChange(config.copy(extraHashtags = it)) },
        label = { Text("Extra hashtags for every post") }, singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = config.forwarderBotId, onValueChange = { onChange(config.copy(forwarderBotId = it.trim())) },
        label = { Text("Forwarder bot id for /fwd (only if several run)") }, singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Shuffle queue order", modifier = Modifier.weight(1f))
        Switch(checked = config.shuffleQueue, onCheckedChange = { onChange(config.copy(shuffleQueue = it)) })
    }
}

@Composable
private fun KeywordResponderFields(config: KeywordResponderConfig, onChange: (KeywordResponderConfig) -> Unit) {
    ListTextField(
        values = config.allowedChatIds,
        onValues = { onChange(config.copy(allowedChatIds = it)) },
        label = "Allowed chat IDs (blank = all)",
        splitOnSpaces = true
    )
    config.rules.forEachIndexed { index, rule ->
        KeywordRuleEditor(
            rule = rule,
            onChange = { updated -> onChange(config.copy(rules = config.rules.toMutableList().also { it[index] = updated })) },
            onRemove = { onChange(config.copy(rules = config.rules.filterIndexed { i, _ -> i != index })) }
        )
    }
    OutlinedButton(onClick = { onChange(config.copy(rules = config.rules + KeywordRule())) }) { Text("Add keyword rule") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForwarderEditorFields(
    accounts: List<com.infinity.dailygroupmessenger.model.AccountConfig>,
    config: ForwarderConfig,
    onConfigChange: (ForwarderConfig) -> Unit
) {
    Text(
        "Runs as one of your logged-in accounts and forwards new posts of the source channels (the account must " +
            "have joined them) to the target. While a daily send or login needs the account, the forwarder pauses " +
            "and then catches up.",
        style = MaterialTheme.typography.bodySmall
    )
    Text("Account", fontWeight = FontWeight.SemiBold)
    if (accounts.isEmpty()) {
        Text("No accounts yet: add and log in one in the Schedule tab.", style = MaterialTheme.typography.bodySmall)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        accounts.forEach { account ->
            FilterChip(
                selected = config.accountId == account.id,
                onClick = { onConfigChange(config.copy(accountId = account.id)) },
                label = { Text(account.name.ifBlank { account.id.take(6) } + if (account.authorized) "" else " (not logged in)") }
            )
        }
    }
    ListTextField(
        values = config.sources,
        onValues = { onConfigChange(config.copy(sources = it)) },
        label = "Source channels (@name, id, or 'me')",
        hint = "One per line or separated by commas. Use 'me' or 'saved' for Saved Messages.",
        splitOnSpaces = true
    )
    OutlinedTextField(
        value = config.target,
        onValueChange = { onConfigChange(config.copy(target = it.trim())) },
        label = { Text("Target (@your_queue_bot, @channel or id)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    ListTextField(
        values = config.extraTargets,
        onValues = { onConfigChange(config.copy(extraTargets = it)) },
        label = "Also forward to (optional)",
        hint = "More targets, one per line or separated by commas",
        splitOnSpaces = true
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Toggle(config.mediaOnly, "Media only") { onConfigChange(config.copy(mediaOnly = it)) }
        Toggle(config.photosOnly, "Photos only") { onConfigChange(config.copy(photosOnly = it)) }
        Toggle(config.documentsOnly, "Documents only") { onConfigChange(config.copy(documentsOnly = it)) }
        Toggle(config.skipForwards, "Skip forwarded") { onConfigChange(config.copy(skipForwards = it)) }
        Toggle(config.skipLinks, "Skip links") { onConfigChange(config.copy(skipLinks = it)) }
        Toggle(config.skipButtons, "Skip buttons") { onConfigChange(config.copy(skipButtons = it)) }
        Toggle(config.dropAuthor, "No forward header") { onConfigChange(config.copy(dropAuthor = it)) }
        Toggle(config.backfillAllOnStart, "Backfill all on start") { onConfigChange(config.copy(backfillAllOnStart = it)) }
        Toggle(config.dryRun, "Dry run") { onConfigChange(config.copy(dryRun = it)) }
    }
    ListTextField(
        values = config.requireTags,
        onValues = { onConfigChange(config.copy(requireTags = it)) },
        label = "Required tags (optional)",
        hint = "Only forward posts whose caption contains at least one tag, e.g. #share",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.fileExtensions,
        onValues = { onConfigChange(config.copy(fileExtensions = it)) },
        label = "File extensions (optional)",
        hint = "Only forward documents ending with these extensions, e.g. pdf, zip, apk",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.skipWords,
        onValues = { onConfigChange(config.copy(skipWords = it)) },
        label = "Skip posts containing"
    )
    ListTextField(
        values = config.allowLinks,
        onValues = { onConfigChange(config.copy(allowLinks = it)) },
        label = "Allowed links (never skipped)",
        hint = "Domains, @handles or paths: pixiv.net, @mychannel, t.me/mychannel. Links to the source channel itself are always allowed.",
        splitOnSpaces = true
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.forwardDelaySec, "Delay (s)", Modifier.weight(1f)) {
            onConfigChange(config.copy(forwardDelaySec = it.coerceIn(0, 600)))
        }
        IntField(config.backfillOnStart, "Backfill last N", Modifier.weight(1f)) {
            onConfigChange(config.copy(backfillOnStart = it.coerceIn(0, 500)))
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.backfillDelaySec, "Backfill delay (s)", Modifier.weight(1f)) {
            onConfigChange(config.copy(backfillDelaySec = it.coerceIn(0, 600)))
        }
        IntField(config.maxCaptionLen, "Max caption (0=off)", Modifier.weight(1f)) {
            onConfigChange(config.copy(maxCaptionLen = it.coerceIn(0, 4096)))
        }
    }
    OutlinedTextField(
        value = config.joinsChannel,
        onValueChange = { onConfigChange(config.copy(joinsChannel = it.trim())) },
        label = { Text("Join requests channel (optional)") },
        supportingText = { Text("Your account must be an admin there. Approve the backlog from the bot's Tools.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    IntField(config.joinsDelaySec, "Seconds between approvals") {
        onConfigChange(config.copy(joinsDelaySec = it.coerceIn(1, 600)))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SavedMessagesSharerEditorFields(
    accounts: List<com.infinity.dailygroupmessenger.model.AccountConfig>,
    config: ForwarderConfig,
    onConfigChange: (ForwarderConfig) -> Unit
) {
    Text(
        "Watches your Telegram Saved Messages as your logged-in account and automatically shares matching " +
            "files or media to your target group(s) or channel(s). While a daily send or login needs the " +
            "account, it pauses and then catches up.",
        style = MaterialTheme.typography.bodySmall
    )
    Text("Account", fontWeight = FontWeight.SemiBold)
    if (accounts.isEmpty()) {
        Text("No accounts yet: add and log in one in the Schedule tab.", style = MaterialTheme.typography.bodySmall)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        accounts.forEach { account ->
            FilterChip(
                selected = config.accountId == account.id,
                onClick = { onConfigChange(config.copy(accountId = account.id)) },
                label = { Text(account.name.ifBlank { account.id.take(6) } + if (account.authorized) "" else " (not logged in)") }
            )
        }
    }
    OutlinedTextField(
        value = config.target,
        onValueChange = { onConfigChange(config.copy(target = it.trim())) },
        label = { Text("Target group or channel (@name or id)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    ListTextField(
        values = config.extraTargets,
        onValues = { onConfigChange(config.copy(extraTargets = it)) },
        label = "Also share to (optional)",
        hint = "More groups or channels, one per line or separated by commas",
        splitOnSpaces = true
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Toggle(config.documentsOnly, "Documents only") { onConfigChange(config.copy(documentsOnly = it)) }
        Toggle(config.mediaOnly, "Media only") { onConfigChange(config.copy(mediaOnly = it)) }
        Toggle(config.photosOnly, "Photos only") { onConfigChange(config.copy(photosOnly = it)) }
        Toggle(config.dropAuthor, "No forward header") { onConfigChange(config.copy(dropAuthor = it)) }
        Toggle(config.backfillAllOnStart, "Backfill all on start") { onConfigChange(config.copy(backfillAllOnStart = it)) }
        Toggle(config.dryRun, "Dry run") { onConfigChange(config.copy(dryRun = it)) }
    }
    ListTextField(
        values = config.requireTags,
        onValues = { onConfigChange(config.copy(requireTags = it)) },
        label = "Required tags (optional)",
        hint = "Only share items whose caption contains at least one tag, e.g. #share. Blank = share all.",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.fileExtensions,
        onValues = { onConfigChange(config.copy(fileExtensions = it)) },
        label = "File extensions (optional)",
        hint = "Only share documents ending with these extensions, e.g. pdf, zip, apk. Blank = any file.",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.skipWords,
        onValues = { onConfigChange(config.copy(skipWords = it)) },
        label = "Skip posts containing (optional)"
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IntField(config.forwardDelaySec, "Delay (s)", Modifier.weight(1f)) {
            onConfigChange(config.copy(forwardDelaySec = it.coerceIn(0, 600)))
        }
        IntField(config.backfillOnStart, "Backfill last N", Modifier.weight(1f)) {
            onConfigChange(config.copy(backfillOnStart = it.coerceIn(0, 500)))
        }
    }
    IntField(config.backfillDelaySec, "Backfill delay (s)") {
        onConfigChange(config.copy(backfillDelaySec = it.coerceIn(0, 600)))
    }
}

@Composable
private fun Toggle(selected: Boolean, label: String, onChange: (Boolean) -> Unit) {
    FilterChip(selected = selected, onClick = { onChange(!selected) }, label = { Text(label) })
}

@Composable
private fun IntField(value: Int, label: String, modifier: Modifier = Modifier, onValue: (Int) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { raw -> raw.filter(Char::isDigit).take(7).toIntOrNull()?.let(onValue) },
        label = { Text(label) },
        singleLine = true,
        modifier = modifier.fillMaxWidth()
    )
}

/**
 * Multi-value text field. It keeps what the user typed (so Enter and commas stay in the box) and
 * reports the parsed list on every change. Entries may be separated by new lines or commas.
 */
@Composable
private fun ListTextField(
    values: List<String>,
    onValues: (List<String>) -> Unit,
    label: String,
    hint: String = "One per line, or separated by commas",
    splitOnSpaces: Boolean = false
) {
    var text by rememberSaveable { mutableStateOf(values.joinToString("\n")) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            onValues(parseList(it, splitOnSpaces))
        },
        label = { Text(label) },
        supportingText = { Text(hint) },
        minLines = 2,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth()
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NativeBotEditorFields(
    module: NativeModuleType,
    onModuleChange: (NativeModuleType) -> Unit,
    token: String,
    onTokenChange: (String) -> Unit,
    tokenTest: TokenTestResult?,
    onTestToken: () -> Unit,
    joinCfg: JoinApproverConfig,
    onJoinCfgChange: (JoinApproverConfig) -> Unit,
    cleanCfg: CleanCopyConfig,
    onCleanCfgChange: (CleanCopyConfig) -> Unit,
    queueCfg: QueuePosterConfig,
    onQueueCfgChange: (QueuePosterConfig) -> Unit,
    keywordCfg: KeywordResponderConfig,
    onKeywordCfgChange: (KeywordResponderConfig) -> Unit
) {
    Text("Module", fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NativeModuleType.entries.forEach { candidate ->
            FilterChip(
                selected = module == candidate,
                onClick = { onModuleChange(candidate) },
                label = { Text(moduleLabel(candidate)) }
            )
        }
    }
    OutlinedTextField(
        value = token,
        onValueChange = onTokenChange,
        label = { Text("Bot token (from @BotFather)") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth()
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = onTestToken) { Text("Test Token") }
        Spacer(Modifier.size(8.dp))
        tokenTest?.let { result ->
            Text(
                result.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (result.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
    }
    when (module) {
        NativeModuleType.JOIN_APPROVER -> JoinApproverFields(joinCfg, onJoinCfgChange)
        NativeModuleType.CLEAN_COPY -> CleanCopyFields(cleanCfg, onCleanCfgChange)
        NativeModuleType.QUEUE_POSTER -> QueuePosterFields(queueCfg, onQueueCfgChange)
        NativeModuleType.KEYWORD_RESPONDER -> KeywordResponderFields(keywordCfg, onKeywordCfgChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JoinApproverFields(config: JoinApproverConfig, onChange: (JoinApproverConfig) -> Unit) {
    ListTextField(
        values = config.targetChatIds,
        onValues = { onChange(config.copy(targetChatIds = it)) },
        label = "Chat IDs or @usernames (blank = all)",
        splitOnSpaces = true
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = config.mode == JoinApproverConfig.MODE_APPROVE_ALL,
            onClick = { onChange(config.copy(mode = JoinApproverConfig.MODE_APPROVE_ALL)) },
            label = { Text("Approve") }
        )
        FilterChip(
            selected = config.mode == JoinApproverConfig.MODE_DECLINE_ALL,
            onClick = { onChange(config.copy(mode = JoinApproverConfig.MODE_DECLINE_ALL)) },
            label = { Text("Decline") }
        )
    }
    IntField(config.delaySec, "Delay before action (seconds)") { onChange(config.copy(delaySec = it)) }
    OutlinedTextField(
        value = config.welcomeDmText,
        onValueChange = { onChange(config.copy(welcomeDmText = it)) },
        label = { Text("Welcome DM text (optional)") },
        minLines = 2,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun CleanCopyFields(config: CleanCopyConfig, onChange: (CleanCopyConfig) -> Unit) {
    ListTextField(
        values = config.sourceChatIds,
        onValues = { onChange(config.copy(sourceChatIds = it)) },
        label = "Source chat IDs/@usernames (blank = all)",
        splitOnSpaces = true
    )
    OutlinedTextField(
        value = config.destChatId,
        onValueChange = { onChange(config.copy(destChatId = it.trim())) },
        label = { Text("Destination chat ID or @channel") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    ListTextField(
        values = config.extraDestChatIds,
        onValues = { onChange(config.copy(extraDestChatIds = it)) },
        label = "Also copy to (optional)",
        hint = "More destinations, one per line or separated by commas",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.requiredHashtags,
        onValues = { onChange(config.copy(requiredHashtags = it)) },
        label = "Required hashtags (all must match)",
        splitOnSpaces = true
    )
    ListTextField(
        values = config.blockedWords,
        onValues = { onChange(config.copy(blockedWords = it)) },
        label = "Blocked words or phrases"
    )
    OutlinedTextField(
        value = config.footerText,
        onValueChange = { onChange(config.copy(footerText = it)) },
        label = { Text("Footer appended to captions") },
        modifier = Modifier.fillMaxWidth()
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Strip original caption", modifier = Modifier.weight(1f))
        Switch(checked = config.stripCaption, onCheckedChange = { onChange(config.copy(stripCaption = it)) })
    }
}
