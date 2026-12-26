package us.voidpoint.arqs.chat.runtime.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * Reports every change of the default network, a VPN turning on or off included. The first network
 * seen at registration is not a change.
 */
internal fun watchDefaultNetwork(context: Context, changed: () -> Unit) {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
    var current: Network? = manager.activeNetwork
    manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == current) return
            current = network
            changed()
        }

        override fun onLost(network: Network) {
            if (network == current) current = null
        }
    })
}
