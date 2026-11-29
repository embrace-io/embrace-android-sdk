package io.embrace.android.embracesdk.internal.otel.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateExportConfigTest {

    @Test
    fun `an app with no log or span receivers has no rendering`() {
        assertNull(StateRendering.resolve(null, hasLogReceiver = false, hasSpanReceiver = false))
        assertNull(StateRendering.resolve("verbose", hasLogReceiver = false, hasSpanReceiver = false))
    }

    @Test
    fun `an app with log receivers defaults to association`() {
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve(null, hasLogReceiver = true, hasSpanReceiver = false))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve(null, hasLogReceiver = true, hasSpanReceiver = true))
    }

    @Test
    fun `an app with only span receivers defaults to verbose`() {
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve(null, hasLogReceiver = false, hasSpanReceiver = true))
    }

    @Test
    fun `a configured rendering wins over the default`() {
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve("verbose", hasLogReceiver = true, hasSpanReceiver = false))
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve("association", hasLogReceiver = false, hasSpanReceiver = true))
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve("VERBOSE", hasLogReceiver = true, hasSpanReceiver = true))
    }

    @Test
    fun `a rendering that is not recognized falls back to the default`() {
        assertEquals(StateRendering.ASSOCIATION, StateRendering.resolve("other", hasLogReceiver = true, hasSpanReceiver = true))
        assertEquals(StateRendering.VERBOSE, StateRendering.resolve("other", hasLogReceiver = false, hasSpanReceiver = true))
    }
}
