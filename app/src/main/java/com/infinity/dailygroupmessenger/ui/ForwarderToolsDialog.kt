package com.infinity.dailygroupmessenger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.infinity.dailygroupmessenger.bot.forwarder.BackfillParser
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Live controls of a running channel forwarder: backfill past posts, pause, cancel, forget progress. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ForwarderToolsDialog(bot: BotConfig, onDismiss: () -> Unit) {
    var statusText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var spec by remember { mutableStateOf("") }
    var fromDate by remember { mutableStateOf("") }
    var toDate by remember { mutableStateOf("") }
    var fromId by remember { mutableStateOf("") }
    var toId by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("") }
    var redo by remember { mutableStateOf(false) }
    var dryRun by remember { mutableStateOf(true) }
    var joinAmount by remember { mutableStateOf("50") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(bot.id) {
        while (true) {
            statusText = BotManager.forwarderControl(bot.id)?.statusText() ?: "The forwarder is not running."
            delay(2_000L)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${bot.name.ifBlank { "Forwarder" }} · tools") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(statusText, style = MaterialTheme.typography.bodySmall)
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }

                Text("Backfill past posts", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = spec, onValueChange = { spec = it.trim() },
                    label = { Text("How many (e.g. 50, or all)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fromDate, onValueChange = { fromDate = it },
                        label = { Text("From date") }, placeholder = { Text("2026-11-01") }, singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = toDate, onValueChange = { toDate = it },
                        label = { Text("To date") }, placeholder = { Text("2026-12-01") }, singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fromId, onValueChange = { fromId = it.filter(Char::isDigit) },
                        label = { Text("From id") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = toId, onValueChange = { toId = it.filter(Char::isDigit) },
                        label = { Text("To id") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = source, onValueChange = { source = it },
                    label = { Text("Only this source (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = spec.equals("all", true),
                        onClick = { spec = if (spec.equals("all", true)) "" else "all" },
                        label = { Text("Backfill all") }
                    )
                    FilterChip(selected = dryRun, onClick = { dryRun = !dryRun }, label = { Text("Dry run") })
                    FilterChip(selected = redo, onClick = { redo = !redo }, label = { Text("Redo handled posts") })
                }
                Text(
                    "Posts an earlier run already handled are skipped. A date or id window never moves the live position.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = {
                        message = when (
                            val parsed = BackfillParser.parse(spec, fromDate, toDate, fromId, toId, source, redo, dryRun)
                        ) {
                            is BackfillParser.Result.Error -> parsed.message
                            is BackfillParser.Result.Ok ->
                                BotManager.forwarderControl(bot.id)?.submitBackfill(parsed.request)
                                    ?: "The forwarder is not running."
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (dryRun) "Preview backfill (dry run)" else "Start backfill") }

                val compactPad = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                ) {
                    OutlinedButton(
                        onClick = { message = BotManager.forwarderControl(bot.id)?.setPaused(true) },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Pause", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    OutlinedButton(
                        onClick = { message = BotManager.forwarderControl(bot.id)?.setPaused(false) },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Resume", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    OutlinedButton(
                        onClick = { message = BotManager.forwarderControl(bot.id)?.cancelBackfill() },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Cancel", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }
                Text("Join requests", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                OutlinedTextField(
                    value = joinAmount, onValueChange = { joinAmount = it.trim() },
                    label = { Text("How many to approve (number or all)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = { scope.launch { message = BotManager.forwarderControl(bot.id)?.joinsCount() } },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Count", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    Button(
                        onClick = {
                            val amount = if (joinAmount.equals("all", true)) 0 else joinAmount.toIntOrNull()?.takeIf { it > 0 }
                            message = if (amount == null) "Enter a number, or all." else BotManager.forwarderControl(bot.id)?.approveJoins(amount)
                        },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Approve", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    OutlinedButton(
                        onClick = { message = BotManager.forwarderControl(bot.id)?.stopJoins() },
                        contentPadding = compactPad,
                        modifier = Modifier.weight(1f)
                    ) { Text("Stop", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }
                OutlinedButton(
                    onClick = { message = BotManager.forwarderControl(bot.id)?.resetProgress(source) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (source.isBlank()) "Forget progress of all sources" else "Forget progress of this source") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
