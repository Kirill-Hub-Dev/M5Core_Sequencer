package com.m5core2.sequencer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL

object NetworkUtils {

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /**
     * Finds the active Wi-Fi Network so local requests to M5Core2 are never routed over cellular data.
     */
    @Suppress("DEPRECATION")
    fun findWifiNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null

        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return active
            }
        }

        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return network
            }
        }
        return null
    }

    fun isWifiConnected(context: Context): Boolean = findWifiNetwork(context) != null

    fun isIpv4Literal(host: String): Boolean = IPV4_REGEX.matches(host.trim())

    /**
     * Resolves a hostname (including .local mDNS names) to a numeric IPv4 address ONCE over the Wi-Fi network,
     * eliminating ~1s per-chunk mDNS resolution delays and intermittent UnknownHostException timeouts.
     */
    fun resolveHostToIpv4(context: Context, rawHost: String, preferredNetwork: Network? = null): String {
        val clean = rawHost.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        if (clean.isEmpty() || isIpv4Literal(clean)) return clean

        val wifiNet = preferredNetwork ?: findWifiNetwork(context)
        val addresses: Array<InetAddress> = try {
            if (wifiNet != null) {
                wifiNet.getAllByName(clean)
            } else {
                InetAddress.getAllByName(clean)
            }
        } catch (_: Throwable) {
            return clean
        }

        val ipv4 = addresses.firstOrNull { it is Inet4Address }?.hostAddress
        return ipv4 ?: addresses.firstOrNull()?.hostAddress ?: clean
    }

    /**
     * Opens an HttpURLConnection bound specifically to the Wi-Fi network when available.
     * Passing [cachedNetwork] avoids repeated ConnectivityManager scans on every chunk.
     */
    fun openControllerConnection(
        context: Context,
        url: URL,
        cachedNetwork: Network? = null
    ): HttpURLConnection {
        val wifiNet = cachedNetwork ?: findWifiNetwork(context)
        return if (wifiNet != null) {
            wifiNet.openConnection(url) as HttpURLConnection
        } else {
            url.openConnection() as HttpURLConnection
        }
    }
}
