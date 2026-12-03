package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.createStateV2ConfigService
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The network as a state that is reported to the state recorder.
 */
internal class NetworkStateDataSourceRecorderTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var declarations: MutableList<StateDeclaration>
    private lateinit var updates: MutableList<StateUpdate>
    private lateinit var dataSource: NetworkStateDataSource

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(configService = createStateV2ConfigService())
        declarations = mutableListOf()
        updates = mutableListOf()
        args.eventBus.addHandler(StateDeclaration.KEY) { declarations += it }
        args.eventBus.addHandler(StateUpdate.KEY) { updates += it }
        dataSource = NetworkStateDataSource(args).apply { onDataCaptureEnabled() }
    }

    @Test
    fun `the network is declared with the ordinary limit, no keys, and as a state only the platform reports`() {
        val declaration = declarations.single()
        assertEquals("network", declaration.name)
        assertEquals(100, declaration.changeLimit)
        assertTrue(declaration.attributeKeys.isEmpty())
        assertNull(declaration.hostedReports)
    }

    @Test
    fun `network state begins as unknown and is never flagged generated`() {
        dataSource.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
        dataSource.onNetworkConnectivityStatusChanged(ConnectivityStatus.None)

        assertEquals("unknown", updates.first().value)
        assertEquals(3, updates.size)
        assertTrue(updates.none { it.generated })
    }

    @Test
    fun `every network status is reported under the text the per-state span has for it`() {
        listOf(
            ConnectivityStatus.Wifi(true),
            ConnectivityStatus.Wifi(false),
            ConnectivityStatus.Wan(true),
            ConnectivityStatus.Wan(false),
            ConnectivityStatus.Unknown(false),
            ConnectivityStatus.Unverified,
            ConnectivityStatus.None,
            ConnectivityStatus.Unknown(true),
        ).forEach(dataSource::onNetworkConnectivityStatusChanged)

        assertEquals(
            listOf("unknown", "wifi", "wifi_connecting", "wan", "wan_connecting", "unknown_connecting", "unverified", "none", "unknown"),
            updates.map { it.value },
        )
    }
}
