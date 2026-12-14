package dev.megaclient.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network as AndroidNetwork
import android.net.NetworkCapabilities
import dev.megaclient.settings.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which kind of connection the device's default network is: mobile data or anything else. */
class NetworkMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private val _network = MutableStateFlow(
        kindOf(connectivity.getNetworkCapabilities(connectivity.activeNetwork)),
    )
    val network: StateFlow<Network> = _network.asStateFlow()

    private val _connections = MutableStateFlow(0)

    /** Goes up each time the device gets a connection, so failed fetches can be retried. */
    val connections: StateFlow<Int> = _connections.asStateFlow()

    init {
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: AndroidNetwork) {
                _connections.value++
            }

            override fun onCapabilitiesChanged(network: AndroidNetwork, caps: NetworkCapabilities) {
                _network.value = kindOf(caps)
            }
        })
    }

    private fun kindOf(caps: NetworkCapabilities?): Network =
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) Network.MOBILE else Network.WIFI
}
