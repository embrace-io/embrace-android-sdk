package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSpanValuesTest {

    private val start =
        StateSnapshot(4, listOf(StateEntry("network", "wifi", false), StateEntry("screen", "Main", true)), 10)

    @Test
    fun `start values only while running`() {
        val values = StateSpanValues(start)
        assertEquals(4L, values.startSeq)
        assertEquals(
            mapOf(
                StateAttributeKeys.VALUE_PREFIX + "network" to "wifi",
                StateAttributeKeys.VALUE_TYPE_PREFIX + "screen" to "system",
                StateAttributeKeys.VALUE_PREFIX + "screen" to "Main",
            ),
            values.verboseAttributes(),
        )
    }

    @Test
    fun `end values only for states that differ`() {
        val values = StateSpanValues(start)
        values.end = StateSnapshot(
            6,
            listOf(StateEntry("network", "none", false), StateEntry("screen", "Main", true), StateEntry("power", "low", false)),
            20,
        )
        val attributes = values.verboseAttributes()
        assertEquals("none", attributes[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        assertEquals("low", attributes[StateAttributeKeys.END_VALUE_PREFIX + "power"])
        assertTrue(attributes.keys.none { it == StateAttributeKeys.END_VALUE_PREFIX + "screen" })
        assertEquals(5, attributes.size)
    }

    @Test
    fun `a value that becomes generated counts as different`() {
        val values = StateSpanValues(start)
        values.end = StateSnapshot(5, listOf(StateEntry("network", "wifi", true), StateEntry("screen", "Main", true)), 20)
        val attributes = values.verboseAttributes()
        assertEquals("system", attributes[StateAttributeKeys.END_VALUE_TYPE_PREFIX + "network"])
        assertEquals("wifi", attributes[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        val keys = attributes.keys.toList()
        assertEquals(
            keys.indexOf(StateAttributeKeys.END_VALUE_TYPE_PREFIX + "network") + 1,
            keys.indexOf(StateAttributeKeys.END_VALUE_PREFIX + "network"),
        )
    }

    @Test
    fun `no end values when nothing changed`() {
        val values = StateSpanValues(start)
        values.end = start
        assertEquals(3, values.verboseAttributes().size)
    }

    @Test
    fun `span started before any value shows only end values`() {
        val values = StateSpanValues(StateSnapshot.EMPTY)
        values.end = StateSnapshot(1, listOf(StateEntry("network", "wifi", false)), 20)
        assertEquals(0L, values.startSeq)
        assertEquals(mapOf(StateAttributeKeys.END_VALUE_PREFIX + "network" to "wifi"), values.verboseAttributes())
    }

    @Test
    fun `span started outside the window shows nothing`() {
        val values = StateSpanValues(null)
        values.end = StateSnapshot(1, listOf(StateEntry("network", "wifi", false)), 20)
        assertEquals(0L, values.startSeq)
        assertTrue(values.verboseAttributes().isEmpty())
    }
}
