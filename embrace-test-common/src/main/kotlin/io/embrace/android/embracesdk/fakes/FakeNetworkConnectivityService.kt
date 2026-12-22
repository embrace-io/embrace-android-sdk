package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.capture.connectivity.NetworkConnectivityListener
import io.embrace.android.embracesdk.internal.capture.connectivity.NetworkConnectivityService
import java.util.concurrent.CopyOnWriteArrayList

class FakeNetworkConnectivityService(
    initialConnectivityStatus: ConnectivityStatus = ConnectivityStatus.Unverified,
    private val executor: BlockingScheduledExecutorService? = null,
) : NetworkConnectivityService {

    private val networkConnectivityListeners = CopyOnWriteArrayList<NetworkConnectivityListener>()
    val listeners: List<NetworkConnectivityListener> get() = networkConnectivityListeners
    var connectivityStatus: ConnectivityStatus = initialConnectivityStatus
        set(value) {
            field = value
            notifyListeners()
        }

    /**
     * When set, adding a listener throws this instead.
     */
    var addListenerFailure: Throwable? = null

    var registered: Boolean = false
        private set

    private val lock = Any()

    @Volatile
    private var closed = false

    override fun addNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        addListenerFailure?.let { throw it }
        synchronized(lock) {
            if (closed) {
                return
            }
            networkConnectivityListeners.add(listener)
        }
        runOnThread {
            if (!closed) {
                listener.onNetworkConnectivityStatusChanged(connectivityStatus)
            }
        }
    }

    override fun removeNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        networkConnectivityListeners.remove(listener)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            networkConnectivityListeners.clear()
        }
    }

    override fun register() {
        registered = true
    }

    private fun notifyListeners() {
        runOnThread {
            for (listener in networkConnectivityListeners) {
                if (closed) {
                    break
                }
                listener.onNetworkConnectivityStatusChanged(connectivityStatus)
            }
        }
    }

    private fun runOnThread(action: () -> Unit = {}) {
        if (executor == null) {
            action()
        } else {
            executor.submit {
                action()
            }
        }
    }
}
