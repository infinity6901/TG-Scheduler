package com.infinity.dailygroupmessenger.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** True when Android will not put this app under battery optimization (Doze app standby restrictions). */
internal fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

/** Asks the system to exempt the app from battery optimization; falls back to the general settings list. */
@SuppressLint("BatteryLife")
internal fun requestIgnoreBatteryOptimizations(context: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(direct) }.recoverCatching { context.startActivity(list) }
}

/** Phone-maker specific hint, because stock Android settings alone are often not enough overnight. */
internal fun oemBatteryHint(manufacturer: String = Build.MANUFACTURER): String = when (manufacturer.lowercase()) {
    "oneplus", "oppo", "realme" ->
        "OnePlus/Oppo/Realme: Settings > Battery > disable \"Sleep standby optimization\" and allow Auto-launch and Background activity for this app."
    "xiaomi", "redmi", "poco" ->
        "Xiaomi/Redmi/Poco: Settings > Apps > Manage apps > this app > Autostart ON, and Battery saver > No restrictions."
    "samsung" ->
        "Samsung: Settings > Battery > Background usage limits > remove this app from \"Sleeping apps\" and \"Deep sleeping apps\"."
    "huawei", "honor" ->
        "Huawei/Honor: Settings > Apps > App launch > this app > Manage manually, with all three switches ON."
    "vivo", "iqoo" ->
        "Vivo: Settings > Battery > Background power consumption > this app > Allow."
    else -> "Some phone makers add their own battery limits: allow background activity and auto-start for this app in the system settings."
}

@Composable
fun BatteryOptimizationRow() {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    // The user returns from the system dialog without any callback, so re-check periodically.
    LaunchedEffect(Unit) {
        while (true) {
            exempt = isIgnoringBatteryOptimizations(context)
            delay(2_000L)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
        if (exempt) {
            Text(
                "Battery optimization: exempt (good for overnight bots).",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Text(
                "Battery optimization is ON for this app. Android may pause bots when the screen is off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            Row {
                OutlinedButton(onClick = { requestIgnoreBatteryOptimizations(context) }) {
                    Text("Allow unrestricted battery use")
                }
            }
        }
        Text(oemBatteryHint(), style = MaterialTheme.typography.bodySmall)
    }
}
