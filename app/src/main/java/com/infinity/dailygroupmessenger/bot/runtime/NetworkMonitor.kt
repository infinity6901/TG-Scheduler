package com.infinity.dailygroupmessenger.bot.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * Monitors default-network changes so a native bot stuck in a long-polling `getUpdates` call can
 * abort its socket immediately when Wi-Fi <-> cellular switches, instead of waiting for the poll
 * timeout to expire.
 */
class NetworkMonitor(private val context: Context) {

    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start(onAvailable: () -> Unit) {
        if (callback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { onAvailable() }
            }
        }
        callback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    fun stop() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }
}
