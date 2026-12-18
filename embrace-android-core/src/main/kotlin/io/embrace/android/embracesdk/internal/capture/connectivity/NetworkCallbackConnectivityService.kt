package io.embrace.android.embracesdk.internal.capture.connectivity

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.atomic.AtomicReference

internal class NetworkCallbackConnectivityService(
    private val backgroundWorker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val connectivityManager: Lazy<ConnectivityManager?>,
    private val toStatus: (NetworkCapabilities) -> ConnectivityStatus = {
        connectivityStatus(it::hasCapability, it::hasTransport)
    },
) : NetworkConnectivityService, ConnectivityManager.NetworkCallback() {

    private var currentNetwork: AtomicReference<Network?> = AtomicReference(null)
    private val currentStatus = AtomicReference<ConnectivityStatus>(ConnectivityStatus.Unverified)

    // only read and written under lock
    private val listeners = mutableListOf<NetworkConnectivityListener>()
    private val lock = Any()
    private var registered = false

    // written under lock, and read outside it before each listener is called
    @Volatile
    private var closed = false

    override fun onAvailable(network: Network) {
        updateNetwork(network)
    }

    override fun onLost(network: Network) {
        if (network == currentNetwork.get()) {
            updateNetwork(null)
            updateStatus(null, null)
        }
    }

    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        updateStatus(network, networkCapabilities)
    }

    override fun register() {
        backgroundWorker.submit {
            val manager = connectivityManager.value ?: return@submit
            val initialChange = synchronized(lock) {
                if (closed || registered) {
                    return@submit
                }
                // kept outside the guard, so listeners still hear the recorded status when registering fails
                var change: StatusChange? = null
                errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                    manager.activeNetwork?.let { defaultNetwork ->
                        synchronized(currentNetwork) {
                            updateNetwork(defaultNetwork)
                            change = recordStatus(defaultNetwork, manager.getNetworkCapabilities(defaultNetwork))
                        }
                    }
                    manager.registerDefaultNetworkCallback(this)
                    registered = true
                }
                change
            }
            initialChange?.let(::notifyListeners)
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            listeners.clear()
            if (registered) {
                registered = false
                errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                    connectivityManager.value?.unregisterNetworkCallback(this)
                }
            }
        }
    }

    override fun addNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        val status = synchronized(lock) {
            if (closed) {
                return
            }
            listeners.add(listener)
            currentStatus.get()
        }
        if (!closed) {
            errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                listener.onNetworkConnectivityStatusChanged(status)
            }
        }
    }

    override fun removeNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        // the list is copied under lock with each status, which a removal outside it could break mid-copy
        synchronized(lock) {
            listeners.remove(listener)
        }
    }

    private fun updateNetwork(newNetwork: Network?) {
        synchronized(currentNetwork) {
            currentNetwork.set(newNetwork)
        }
    }

    private fun updateStatus(updatedNetwork: Network?, networkCapabilities: NetworkCapabilities?) {
        recordStatus(updatedNetwork, networkCapabilities)?.let(::notifyListeners)
    }

    /**
     * Records the status of [updatedNetwork] when it is the current network, and returns the change when it changed.
     */
    private fun recordStatus(updatedNetwork: Network?, networkCapabilities: NetworkCapabilities?): StatusChange? =
        synchronized(lock) {
            if (closed || updatedNetwork != currentNetwork.get()) {
                return null
            }
            val newStatus = networkCapabilities?.let(toStatus) ?: ConnectivityStatus.None
            if (currentStatus.getAndSet(newStatus) == newStatus) {
                return null
            }
            StatusChange(newStatus, listeners.toList())
        }

    // listeners run outside lock so that close() never waits on one, as a listener can reach app code
    private fun notifyListeners(change: StatusChange) {
        for (listener in change.listeners) {
            // the listeners were taken before a close() that a listener or another thread may have made since
            if (closed) {
                return
            }
            errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                listener.onNetworkConnectivityStatusChanged(change.status)
            }
        }
    }

    /**
     * A recorded status and the listeners registered when it was recorded, so that a listener added after it hears it
     * only once, from [addNetworkConnectivityListener].
     */
    private class StatusChange(val status: ConnectivityStatus, val listeners: List<NetworkConnectivityListener>)
}

/**
 * Maps a network's capabilities to the [ConnectivityStatus] reported for it.
 */
internal fun connectivityStatus(hasCapability: (Int) -> Boolean, hasTransport: (Int) -> Boolean): ConnectivityStatus {
    val canConnect = hasCapability(NET_CAPABILITY_INTERNET)
    val connected = hasCapability(NET_CAPABILITY_VALIDATED)
    return when {
        !canConnect -> ConnectivityStatus.None
        hasTransport(TRANSPORT_WIFI) -> ConnectivityStatus.Wifi(connected)
        hasTransport(TRANSPORT_CELLULAR) -> ConnectivityStatus.Wan(connected)
        else -> ConnectivityStatus.Unknown(connected)
    }
}
