package com.livecaption.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The phone's way to the internet, as far as Android knows. */
data class Connection(
    val state: State,
    /** Changes when the phone switches to another network: whatever was sent through the old one is lost. */
    val network: Long = 0,
) {
    enum class State {
        /** No network, or one that carries nothing at the moment (a phone in a tunnel). */
        NONE,

        /** There is a network, but Android hasn't reached the internet through it, at least not yet. */
        UNSURE,

        /** Android has reached the internet through it. It can still stop working without Android noticing. */
        WORKING,
    }

    val exists get() = state != State.NONE

    companion object {
        val NONE = Connection(State.NONE)
    }
}

/** Follows the phone's connection between [start] and [stop]. */
class ConnectionWatch(
    context: Context,
    /** The phone has another network than before; called before [connection] says so. */
    private val onSwitch: () -> Unit = {},
) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var capabilities: NetworkCapabilities? = null
    private var blocked = false
    private val _connection = MutableStateFlow(
        manager.activeNetwork?.let { judge(it, manager.getNetworkCapabilities(it)) } ?: Connection.NONE,
    )
    val connection: StateFlow<Connection> = _connection

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            blocked = false
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            capabilities = networkCapabilities
            update(network)
        }

        /** Android keeps the app from using the network, for example until a VPN is connected. */
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            this@ConnectionWatch.blocked = blocked
            update(network)
        }

        override fun onLost(network: Network) {
            capabilities = null
            _connection.value = Connection.NONE
        }
    }

    fun start() = manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))

    fun stop() = manager.unregisterNetworkCallback(callback)

    private var latest = _connection.value.network

    private fun update(network: Network) {
        if (network.networkHandle != latest) onSwitch()
        latest = network.networkHandle
        _connection.value = judge(network, capabilities)
    }

    private fun judge(network: Network, capabilities: NetworkCapabilities?) = when {
        blocked || capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) != true -> Connection.NONE
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ->
            Connection(Connection.State.WORKING, network.networkHandle)
        else -> Connection(Connection.State.UNSURE, network.networkHandle)
    }
}
