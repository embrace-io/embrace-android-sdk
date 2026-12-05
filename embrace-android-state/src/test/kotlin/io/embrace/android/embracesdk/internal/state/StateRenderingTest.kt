package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateRenderingTest {

    @Test
    fun `default rendering is association with any log receiver and verbose with span receivers only`() {
        assertEquals(StateRendering.ASSOCIATION, resolve("", receivesLogs = true, receivesSpans = false))
        assertEquals(StateRendering.ASSOCIATION, resolve("", receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.VERBOSE, resolve("", receivesLogs = false, receivesSpans = true))
    }

    @Test
    fun `an app's choice stands whatever it receives`() {
        assertEquals(StateRendering.VERBOSE, resolve("verbose", receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.ASSOCIATION, resolve("association", receivesLogs = false, receivesSpans = true))
    }

    @Test
    fun `an unrecognized configured rendering falls back to the receiver-based default`() {
        assertEquals(StateRendering.ASSOCIATION, resolve("Verbose", receivesLogs = true, receivesSpans = true))
        assertEquals(StateRendering.VERBOSE, resolve("compact", receivesLogs = false, receivesSpans = true))
    }

    @Test
    fun `an app that receives nothing has no rendering`() {
        assertNull(resolve("verbose", receivesLogs = false, receivesSpans = false))
    }

    private fun resolve(configured: String, receivesLogs: Boolean, receivesSpans: Boolean) =
        StateRendering.resolve(configured, receivesLogs, receivesSpans)
}
