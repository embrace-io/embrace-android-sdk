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
import java.util.concurrent.CopyOnWriteArrayList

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
    private val networkConnectivityListeners = CopyOnWriteArrayList<NetworkConnectivityListener>()
    private val lock = Any()
    private var registered = false
    private var closed = false

    override fun onReceive(context: Context, intent: Intent) {
        backgroundWorker.submit {
            errorHandler.guardSdkCode(SdkErrorType.NetworkStatusCaptureFail) {
                val connectivityStatus = getCurrentConnectivityStatus()
                synchronized(lock) {
                    if (!closed && lastConnectivityStatus != connectivityStatus) {
                        lastConnectivityStatus = connectivityStatus
                        notifyNetworkConnectivityListeners(connectivityStatus)
                    }
                }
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

    /**
     * Adds a listener for changes in the connectivity status.
     */
    override fun addNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        networkConnectivityListeners.add(listener)
        listener.onNetworkConnectivityStatusChanged(lastConnectivityStatus)
    }

    /**
     * Removes a listener for changes in the connectivity status.
     */
    override fun removeNetworkConnectivityListener(listener: NetworkConnectivityListener) {
        networkConnectivityListeners.remove(listener)
    }

    private fun notifyNetworkConnectivityListeners(status: ConnectivityStatus) {
        for (listener in networkConnectivityListeners) {
            listener.onNetworkConnectivityStatusChanged(status)
        }
    }
}
