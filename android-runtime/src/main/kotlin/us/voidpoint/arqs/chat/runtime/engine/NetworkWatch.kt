package us.voidpoint.arqs.chat.runtime.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Reports every change of the default network, a VPN turning on or off included. The first network
 * seen at registration is not a change.
 */
internal fun watchDefaultNetwork(context: Context, changed: () -> Unit) {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
    var current: Network? = manager.activeNetwork
    var metered: Boolean? = null
    manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == current) return
            current = network
            metered = null
            changed()
        }

        // A network can become or stop counting as mobile data while it stays the same one.
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val now = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val was = metered
            metered = now
            if (was != null && was != now) changed()
        }

        override fun onLost(network: Network) {
            if (network == current) current = null
        }
    })
}
