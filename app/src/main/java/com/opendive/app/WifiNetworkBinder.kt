package com.opendive.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.net.DatagramSocket

/**
 * Finds the active Wi-Fi Network and binds UDP sockets to it so that
 * camera traffic is never routed over 4G/5G cellular data when the
 * camera AP has no internet access.
 */
class WifiNetworkBinder(context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun findWifiNetwork(): Network? {
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        for (net in networks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return net
            }
        }
        return null
    }

    fun bindSocketToWifi(socket: DatagramSocket): Boolean {
        val wifiNet = findWifiNetwork() ?: return false
        return try {
            wifiNet.bindSocket(socket)
            Log.i(TAG, "Bound UDP socket to Wi-Fi network: $wifiNet")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to bind socket to Wi-Fi: ${e.message}")
            false
        }
    }

    fun bindProcessToWifi(): Boolean {
        val wifiNet = findWifiNetwork() ?: return false
        return try {
            cm.bindProcessToNetwork(wifiNet)
        } catch (e: Exception) {
            false
        }
    }

    fun clearProcessBinding() {
        try {
            cm.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "WifiNetworkBinder"
    }
}
