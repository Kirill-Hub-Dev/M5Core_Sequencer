package com.m5core2.sequencer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

object NetworkUtils {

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

    /**
     * Opens an HttpURLConnection bound specifically to the Wi-Fi network when available.
     */
    fun openControllerConnection(context: Context, url: URL): HttpURLConnection {
        val wifiNet = findWifiNetwork(context)
        return if (wifiNet != null) {
            wifiNet.openConnection(url) as HttpURLConnection
        } else {
            url.openConnection() as HttpURLConnection
        }
    }
}
