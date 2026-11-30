package org.melodyne.app.player

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.melodyne.app.di.ServiceLocator

/**
 * Feeds Frugal mode's "Auto" setting: is the phone on mobile data, or is Battery Saver on? It listens for the system
 * telling it so, and only while Auto is selected. It never polls, so it never wakes the phone.
 */
object FrugalMonitor {
    private var started = false

    fun start(app: Application) {
        if (started) return
        started = true
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val pm = app.getSystemService(PowerManager::class.java)
        fun push() {
            ServiceLocator.playback.setEnv(
                runCatching { cm.isActiveNetworkMetered }.getOrDefault(false),
                runCatching { pm.isPowerSaveMode }.getOrDefault(false),
            )
        }
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = push()
            override fun onLost(network: Network) = push()
        }
        val saverReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = push()
        }
        var listening = false
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            ServiceLocator.playback.state.map { it.frugalMode == 2 }.distinctUntilChanged().collect { auto ->
                if (auto && !listening) {
                    listening = true
                    runCatching { cm.registerDefaultNetworkCallback(networkCallback) }
                    runCatching { app.registerReceiver(saverReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)) }
                    push()
                } else if (!auto && listening) {
                    listening = false
                    runCatching { cm.unregisterNetworkCallback(networkCallback) }
                    runCatching { app.unregisterReceiver(saverReceiver) }
                    ServiceLocator.playback.setEnv(false, false)
                }
            }
        }
    }
}
