package io.github.mrsantazos.mp4agif

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address

/** Busca en la red de casa los Chromecast y las teles que lo llevan dentro. */
class CastDevices(context: Context, private val changed: () -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val found = LinkedHashMap<String, CastDevice>()
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var stopped = 0L
    private var search: NsdManager.DiscoveryListener? = null

    @Synchronized fun list(): List<CastDevice> = found.values.distinctBy { it.id }.sortedBy { it.name.lowercase() }

    @Synchronized fun start() {
        if (search != null) return
        // al volver de elegir archivos, por ejemplo, las teles siguen siendo las mismas
        if (System.nanoTime() - stopped > KEEP) found.clear()
        waiting.clear()
        val listener = Search()
        search = listener
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: RuntimeException) {
            Log.e(TAG, "buscar", e)
            search = null
        }
    }

    @Synchronized fun stop() {
        val listener = search ?: return
        search = null
        stopped = System.nanoTime()
        waiting.clear()
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    private inner class Search : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = synchronized(this@CastDevices) {
            Log.e(TAG, "no se puede buscar: $error")
            if (search === this) search = null
        }

        override fun onServiceFound(info: NsdServiceInfo) = synchronized(this@CastDevices) {
            if (search !== this) return
            waiting += info
            resolveNext()
        }

        override fun onServiceLost(info: NsdServiceInfo) {
            synchronized(this@CastDevices) { if (search === this) found.remove(info.serviceName) }
            changed()
        }
    }

    /** De una en una: hasta Android 14 no se puede preguntar por varias a la vez. */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val next = waiting.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                Log.w(TAG, "${info.serviceName}: $error")
                done(null)
            }

            override fun onServiceResolved(info: NsdServiceInfo) = done(info)

            private fun done(info: NsdServiceInfo?) {
                synchronized(this@CastDevices) {
                    resolving = false
                    info?.let(::deviceOf)?.let { found[info.serviceName] = it }
                    resolveNext()
                }
                changed()
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun deviceOf(info: NsdServiceInfo): CastDevice? {
        val host = info.host ?: return null
        fun text(name: String) = info.attributes[name]?.decodeToString()?.takeIf { it.isNotBlank() }
        if (!hasScreen(text("ca"))) return null
        val address = host.hostAddress ?: return null
        // en IPv6 hace falta también por qué red, que ya va en la dirección
        if (host !is Inet4Address) Log.i(TAG, "${info.serviceName} solo tiene IPv6")
        return CastDevice(text("id") ?: info.serviceName, text("fn") ?: info.serviceName, text("md") ?: "Chromecast", address, info.port)
    }

    companion object {
        private const val TAG = "CastDevices"
        private const val KEEP = 300_000_000_000L
        private const val SERVICE = "_googlecast._tcp"

        /** Los altavoces y los grupos de altavoces también se anuncian, pero no pueden enseñar nada. */
        fun hasScreen(capabilities: String?) = capabilities?.toLongOrNull()?.let { it and 1L != 0L } ?: true
    }
}
