package io.embrace.android.embracesdk.internal.otel.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateRenderingTest {

    @Test
    fun `no receivers means no rendering`() {
        assertNull(StateRendering.of(configured = null, hasLogReceivers = false, hasSpanReceivers = false))
        assertNull(StateRendering.of(configured = "verbose", hasLogReceivers = false, hasSpanReceivers = false))
    }

    @Test
    fun `default rendering is association with log receivers and verbose with span receivers only`() {
        assertEquals(StateRendering.ASSOCIATION, StateRendering.of(null, hasLogReceivers = true, hasSpanReceivers = true))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.of(null, hasLogReceivers = true, hasSpanReceivers = false))
        assertEquals(StateRendering.VERBOSE, StateRendering.of(null, hasLogReceivers = false, hasSpanReceivers = true))
    }

    @Test
    fun `configured rendering is honored`() {
        assertEquals(StateRendering.VERBOSE, StateRendering.of("verbose", hasLogReceivers = true, hasSpanReceivers = true))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.of("association", hasLogReceivers = false, hasSpanReceivers = true))
    }

    @Test
    fun `unknown rendering text falls back to the default`() {
        assertEquals(StateRendering.ASSOCIATION, StateRendering.of("VERBOSE", hasLogReceivers = true, hasSpanReceivers = false))
        assertEquals(StateRendering.VERBOSE, StateRendering.of("everything", hasLogReceivers = false, hasSpanReceivers = true))
    }
}
