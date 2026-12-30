package us.voidpoint.arqs.chat.runtime.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * What counts as a change of the default network. A new one is reported when it arrives and again
 * when its capabilities do: only then is it known whether it is mobile data, and a check made on
 * arrival can still see the network before it.
 */
internal class NetworkChanges<N : Any>(private var current: N?, private var metered: Boolean?, private val changed: () -> Unit) {
    private var arriving = false
    private var blocked = false

    fun available(network: N) {
        if (network == current) return
        current = network
        metered = null
        arriving = true
        changed()
    }

    // A network can also become or stop counting as mobile data while it stays the same one.
    fun capabilities(mobile: Boolean) {
        val report = arriving || metered != null && metered != mobile
        metered = mobile
        arriving = false
        if (report) changed()
    }

    /**
     * Android keeps the app off the network, for example in the background with Battery Saver on, and
     * lets it back when it is opened. What was tried in between has failed, and old connections are dead.
     */
    fun blocked(now: Boolean) {
        val before = blocked
        blocked = now
        if (before && !now) changed()
    }

    fun lost(network: N) {
        if (network == current) current = null
    }
}

private fun NetworkCapabilities.mobile() = !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

/**
 * Reports every change of the default network, a VPN turning on or off included, and the end of a
 * time in which Android kept the app off it. The first network
 * seen at registration is not a change.
 */
internal fun watchDefaultNetwork(context: Context, changed: () -> Unit) {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
    val first: Network? = manager.activeNetwork
    val changes = NetworkChanges(first, first?.let(manager::getNetworkCapabilities)?.mobile(), changed)
    manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changes.available(network)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            changes.capabilities(capabilities.mobile())

        // Android 10 and later only.
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = changes.blocked(blocked)

        override fun onLost(network: Network) = changes.lost(network)
    })
}
