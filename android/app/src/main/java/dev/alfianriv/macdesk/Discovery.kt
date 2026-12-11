package dev.alfianriv.macdesk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/** Bonjour browse for agents on the LAN: host id -> current LAN address. */
class Discovery(context: Context, private val onChange: () -> Unit) {
    private val nsd: NsdManager? = context.getSystemService(NsdManager::class.java)
    val found = ConcurrentHashMap<String, String>()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        // Bonjour is a nice-to-have (fresh LAN address); never let it take the app down.
        runCatching { nsd?.discoverServices("_macdesk._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
            .onSuccess { listener = l }
            .onFailure { Log.w("MacDesk", "Bonjour discovery unavailable", it) }
    }

    fun stop() {
        listener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        listener = null
    }

    @Suppress("DEPRECATION")  // resolveService is fine for one-shot lookups; its replacement needs API 34
    private fun resolve(info: NsdServiceInfo) {
        runCatching { nsd?.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {}
            override fun onServiceResolved(info: NsdServiceInfo) {
                val id = info.attributes["id"]?.let { String(it) } ?: return
                val ip = info.host?.hostAddress ?: return
                if (found.put(id, ip) != ip) onChange()
            }
        }) }  // FAILURE_ALREADY_ACTIVE etc.: the next onServiceFound retries
    }
}
