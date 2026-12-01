package io.embrace.android.embracesdk.internal.capture.connectivity

import org.junit.Assert.assertEquals
import org.junit.Test

internal class ConnectionTypeTest {

    @Test
    fun `verify deliverability status for each connection type`() {
        ConnectionType.entries.forEach { type ->
            assertEquals(type != ConnectionType.None, type.openForDelivery)
        }
    }

    @Test
    fun `verify conversion to optimistic connectivity status`() {
        assertEquals(OptimisticWifi, ConnectionType.Wifi.toOptimisticStatus())
        assertEquals(OptimisticWan, ConnectionType.Wan.toOptimisticStatus())
        assertEquals(OptimisticUnknown, ConnectionType.Unknown.toOptimisticStatus())
        assertEquals(ConnectivityStatus.None, ConnectionType.None.toOptimisticStatus())
    }
}
