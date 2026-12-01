package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NetworkState.Status
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class NetworkStateDataSourceTest {

    private lateinit var dataSource: NetworkStateDataSource

    @Before
    fun setUp() {
        val args = FakeInstrumentationArgs()
        dataSource = NetworkStateDataSource(args)
    }

    @Test
    fun `every ConnectivityStatus updates the current state properly`() {
        val mapping = mapOf(
            ConnectivityStatus.None to Status.NotReachable,
            ConnectivityStatus.Unverified to Status.Unverified,
            ConnectivityStatus.Wifi(true) to Status.Wifi,
            ConnectivityStatus.Wifi(false) to Status.WifiConnecting,
            ConnectivityStatus.Wan(true) to Status.Wan,
            ConnectivityStatus.Wan(false) to Status.WanConnecting,
            ConnectivityStatus.Unknown(true) to Status.Unknown,
            ConnectivityStatus.Unknown(false) to Status.UnknownConnecting,
        )
        mapping.forEach { (connectivityStatus, expectedState) ->
            dataSource.onNetworkConnectivityStatusChanged(connectivityStatus)
            assertEquals(
                "Expected $expectedState for $connectivityStatus",
                expectedState,
                dataSource.getCurrentStateValue(),
            )
        }
    }
}
