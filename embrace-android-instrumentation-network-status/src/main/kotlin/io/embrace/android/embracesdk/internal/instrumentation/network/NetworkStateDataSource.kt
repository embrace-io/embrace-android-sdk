package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NetworkState
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NetworkState.Status
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.capture.connectivity.NetworkConnectivityListener

class NetworkStateDataSource(
    args: InstrumentationArgs,
) : NetworkConnectivityListener, StateDataSource<Status>(
    args = args,
    stateTypeFactory = ::NetworkState,
    defaultValue = Status.Unknown,
    maxTransitions = MAX_CAPTURED_NETWORK_STATE_TRANSITIONS,
) {
    override fun onNetworkConnectivityStatusChanged(status: ConnectivityStatus) {
        onStateChange(status.toState(), clock.now())
    }

    private fun ConnectivityStatus.toState(): Status =
        when (this) {
            ConnectivityStatus.None -> Status.NotReachable
            ConnectivityStatus.Unverified -> Status.Unverified
            is ConnectivityStatus.Unknown -> {
                if (isConnected) {
                    Status.Unknown
                } else {
                    Status.UnknownConnecting
                }
            }
            is ConnectivityStatus.Wan -> {
                if (isConnected) {
                    Status.Wan
                } else {
                    Status.WanConnecting
                }
            }
            is ConnectivityStatus.Wifi -> {
                if (isConnected) {
                    Status.Wifi
                } else {
                    Status.WifiConnecting
                }
            }
        }
}

internal const val MAX_CAPTURED_NETWORK_STATE_TRANSITIONS = 100
