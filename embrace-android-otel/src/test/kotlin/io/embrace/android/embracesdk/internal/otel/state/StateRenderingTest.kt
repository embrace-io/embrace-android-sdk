package io.embrace.android.embracesdk.internal.otel.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateRenderingTest {

    @Test
    fun `rendering defaults from the registered receivers and honours a recognised configured value`() {
        assertNull(StateRendering.resolve("verbose", receivesLogs = false, receivesSpans = false))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve(null, receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve(null, receivesLogs = true, receivesSpans = false))
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve(null, receivesLogs = false, receivesSpans = true))
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve("verbose", receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve("association", receivesLogs = false, receivesSpans = true))

        // unrecognised strings, including a wrong-case one, resolve as if nothing were configured
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve("VERBOSE", receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve("everything", receivesLogs = false, receivesSpans = true))
    }
}
