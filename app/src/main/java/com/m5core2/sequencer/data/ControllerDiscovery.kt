package com.m5core2.sequencer.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class DiscoveredController(val host: String, val port: Int, val serviceName: String)

class ControllerDiscovery(private val context: Context) {

    @Suppress("DEPRECATION")
    suspend fun discoverFirst(timeoutMs: Long = 5_000L): DiscoveredController? {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("m5seq_mdns_lock")?.apply {
            setReferenceCounted(true)
            runCatching { acquire() }
        }

        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
                    if (nsd == null) {
                        cont.resume(null)
                        return@suspendCancellableCoroutine
                    }

                    var finished = false
                    lateinit var discoveryListener: NsdManager.DiscoveryListener

                    fun finishWith(result: DiscoveredController?) {
                        if (finished) return
                        finished = true
                        runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                        if (cont.isActive) cont.resume(result)
                    }

                    discoveryListener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(serviceType: String) {}

                        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                            if (finished) return
                            nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    val ip = info.host?.hostAddress ?: return
                                    val port = if (info.port > 0) info.port else 80
                                    finishWith(DiscoveredController(ip, port, info.serviceName.orEmpty()))
                                }
                            })
                        }

                        override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                        override fun onDiscoveryStopped(serviceType: String) {}
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finishWith(null)
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    }

                    cont.invokeOnCancellation {
                        if (!finished) {
                            finished = true
                            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                        }
                    }

                    runCatching {
                        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                    }.onFailure {
                        finishWith(null)
                    }
                }
            }
        } finally {
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock.release()
            }
        }
    }

    companion object {
        const val SERVICE_TYPE = "_m5seq._tcp."
    }
}
