package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NetworkState.Status
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
            ConnectivityStatus.None to Status.NOT_REACHABLE,
            ConnectivityStatus.Unverified to Status.UNVERIFIED,
            ConnectivityStatus.Wifi(true) to Status.WIFI,
            ConnectivityStatus.Wifi(false) to Status.WIFI_CONNECTING,
            ConnectivityStatus.Wan(true) to Status.WAN,
            ConnectivityStatus.Wan(false) to Status.WAN_CONNECTING,
            ConnectivityStatus.Unknown(true) to Status.UNKNOWN,
            ConnectivityStatus.Unknown(false) to Status.UNKNOWN_CONNECTING,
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

    @Test
    fun `journaled network state is declared with its limit and no keys and starts as unknown`() {
        val journaledArgs = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    appState = { AppStateConfig(enabled = { true }) },
                    persistence = { PersistenceConfig(multiFileEnabled = { true }) },
                ),
            ),
        )
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        journaledArgs.eventBus.addHandler(StateDeclaration.KEY) { declarations.add(it) }
        journaledArgs.eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }

        NetworkStateDataSource(journaledArgs).onDataCaptureEnabled()

        val declaration = declarations.single()
        assertEquals("network", declaration.name)
        assertEquals(100, declaration.maxChangesInPart)
        assertTrue(declaration.attributeKeys.isEmpty())
        assertEquals(StateValue("unknown", generated = false), updates.single().value)
    }
}
