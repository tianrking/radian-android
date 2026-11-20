package com.opendive.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Keeps local camera sockets on the interface that reaches the camera, including
 * a camera hotspot that Android does not use as its default internet route.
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

    fun openCameraSocket(camera: InetAddress, localPort: Int = 0): DatagramSocket {
        val socket = DatagramSocket(null)
        try {
            val wifi = findWifiNetwork()
            val network = (listOfNotNull(wifi) + cm.allNetworks).firstOrNull { candidate ->
                val capabilities = cm.getNetworkCapabilities(candidate)
                capabilities != null &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    cm.getLinkProperties(candidate)?.routes?.any { route ->
                        route.destination.prefixLength > 0 && route.matches(camera)
                    } == true
            }
            network?.bindSocket(socket)
            socket.bind(InetSocketAddress(localPort))
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }
}
