package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `valueAttributes holds start values plus end values only for states that changed`() {
        val names = listOf("network", "screen-automatic")
        val start = StateSnapshot.of(4, names, listOf(StateValue.of("wifi"), StateValue.of("Initializing", generated = true)))
        val link = SpanStateLink(start)
        assertEquals(
            mapOf(
                "emb.app.state.value.network" to "wifi",
                "emb.app.state.value.screen-automatic" to "Initializing",
                "emb.app.state.value_type.screen-automatic" to "system",
            ),
            link.valueAttributes(),
        )

        link.end = StateSnapshot.of(6, names + "power", listOf(StateValue.of("none"), start.valueAt(1), StateValue.of("low")))
        val ended = link.valueAttributes()
        assertEquals("none", ended["emb.app.state.end_value.network"])
        assertEquals("low", ended["emb.app.state.end_value.power"])
        assertNull(ended["emb.app.state.end_value.screen-automatic"])
        assertEquals("wifi", ended["emb.app.state.value.network"])

        // a span that started before any state had a value shows only what there is at its end
        val early = SpanStateLink(StateSnapshot.EMPTY)
        assertTrue(early.valueAttributes().isEmpty())
        early.end = start
        assertEquals(
            setOf(
                "emb.app.state.end_value.network",
                "emb.app.state.end_value.screen-automatic",
                "emb.app.state.end_value_type.screen-automatic",
            ),
            early.valueAttributes().keys,
        )
    }
}
