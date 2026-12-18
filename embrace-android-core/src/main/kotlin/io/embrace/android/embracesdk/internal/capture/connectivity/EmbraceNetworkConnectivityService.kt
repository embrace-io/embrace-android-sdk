@file:Suppress("DEPRECATION") // uses deprecated APIs for backwards compat

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkInfo
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.registerNotExportedReceiver
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker

/**
 * [connectivityAvailable] returns false when ConnectivityManager is unavailable, and [activeNetworkInfo] reads the
 * active network.
 */
internal class EmbraceNetworkConnectivityService(
    private val context: Context,
    private val backgroundWorker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val connectivityAvailable: () -> Boolean,
    private val activeNetworkInfo: () -> NetworkInfo?,
    private val versionChecker: VersionChecker = BuildVersionChecker,
) : BroadcastReceiver(), NetworkConnectivityService {

    private val intentFilter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)

    @Volatile
    private var lastConnectivityStatus: ConnectivityStatus = ConnectivityStatus.Unverified

    // only read and written under lock
    private val networkConnectivityListeners = mutableListOf<NetworkConnectivityListener>()
    private val lock = Any()
    private var registered = false

    // written under lock, and read outside it before each listener is called
    @Volatile
    private var closed = false

    override fun onReceive(context: Context, intent: Intent) {
        backgroundWorker.submit {
            errorHandler.guardSdkCode(SdkErrorType.NetworkStatusCaptureFail) {
                val connectivityStatus = getCurrentConnectivityStatus()
                // the listeners are taken with the status, so that a listener added after it hears it only once
                val listeners = synchronized(lock) {
                    if (closed || lastConnectivityStatus == connectivityStatus) {
                        null
                    } else {
                        lastConnectivityStatus = connectivityStatus
                        networkConnectivityListeners.toList()
                    }
                }
                listeners?.let { notifyNetworkConnectivityListeners(it, connectivityStatus) }
            }
        }
    }

    private fun getCurrentConnectivityStatus(): ConnectivityStatus {
        return errorHandler.guardSdkCode(SdkErrorType.NetworkStatusCaptureFail, OptimisticUnknown) {
            // if ConnectivityManager is unavailable, assume the network is reachable
            if (!connectivityAvailable()) {
                return@guardSdkCode ConnectivityStatus.Unverified
            }
            val networkInfo = activeNetworkInfo()
            if (networkInfo != null && networkInfo.isConnected) {
                // Network is reachable
                when (networkInfo.type) {
                    ConnectivityManager.TYPE_WIFI -> OptimisticWifi
                    ConnectivityManager.TYPE_MOBILE -> OptimisticWan
                    else -> OptimisticUnknown
                }
            } else {
                // Network is not reachable
                ConnectivityStatus.None
            }
        }
    }

    override fun register() {
        backgroundWorker.submit {
            if (connectivityAvailable()) {
                synchronized(lock) {
                    if (!closed && !registered) {
                        errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                            context.registerNotExportedReceiver(this, intentFilter, versionChecker)
                            registered = true
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            networkConnectivityListeners.clear()
            if (registered) {
                registered = false
                errorHandler.guardSdkCode(SdkErrorType.ConnectivityUpdateFailure) {
                    context.unregisterReceiver(this)
                }
            }
        }
    }

    override fun addNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        val status = synchronized(lock) {
            if (closed) {
                return
            }
            networkConnectivityListeners.add(listener)
            lastConnectivityStatus
        }
        if (!closed) {
            listener.onNetworkConnectivityStatusChanged(status)
        }
    }

    /**
     * Removes a listener for changes in the connectivity status.
     */
    override fun removeNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        // the list is copied under lock with each status, which a removal outside it could break mid-copy
        synchronized(lock) {
            networkConnectivityListeners.remove(listener)
        }
    }

    // listeners run outside lock so that close() never waits on one, as a listener can reach app code
    private fun notifyNetworkConnectivityListeners(
        listeners: List<NetworkConnectivityListener>,
        status: ConnectivityStatus,
    ) {
        for (listener in listeners) {
            // the listeners were taken before a close() that a listener or another thread may have made since
            if (closed) {
                return
            }
            listener.onNetworkConnectivityStatusChanged(status)
        }
    }
}
