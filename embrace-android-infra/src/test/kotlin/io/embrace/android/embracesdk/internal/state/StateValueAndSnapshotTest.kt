package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

internal class StateValueAndSnapshotTest {

    @Test
    fun `truncation yields 2000 chars ending in three dots and keeps surrogate pairs whole`() {
        val exact = "a".repeat(STATE_VALUE_MAX_LENGTH)
        assertSame(exact, StateValue.of(exact).text)

        val over = StateValue.of(exact + "b").text
        assertEquals("a".repeat(STATE_VALUE_MAX_LENGTH - 3) + "...", over)

        // the pair straddles the cut, so the whole pair is left out rather than half of it
        val pair = "😀"
        val straddling = "a".repeat(STATE_VALUE_MAX_LENGTH - 4) + pair + "a".repeat(10)
        assertEquals("a".repeat(STATE_VALUE_MAX_LENGTH - 4) + "...", StateValue.of(straddling).text)

        // the pair ends exactly at the cut, so it is kept whole
        val fitting = "a".repeat(STATE_VALUE_MAX_LENGTH - 5) + pair + "a".repeat(10)
        assertEquals("a".repeat(STATE_VALUE_MAX_LENGTH - 5) + pair + "...", StateValue.of(fitting).text)
    }

    @Test
    fun `equality compares text and the generated flag`() {
        assertEquals(StateValue.of("unknown"), StateValue.of("unknown"))
        assertNotEquals(StateValue.of("unknown"), StateValue.of("unknown", generated = true))
        assertNotEquals(StateValue.of("a"), StateValue.of("b"))
    }

    @Test
    fun `packed text marks generated values with a tilde and escapes separators`() {
        val snapshot = StateSnapshot.of(
            sequence = 9,
            names = listOf("network", "screen-automatic", "odd"),
            values = listOf(StateValue.of("wifi"), StateValue.of("Initializing", generated = true), StateValue.of("a;b=c~d\\e")),
        )
        assertEquals("network=wifi;screen-automatic~Initializing;odd=a\\;b\\=c\\~d\\\\e", snapshot.packed())
        assertSame(snapshot.packed(), snapshot.packed())
        assertEquals("emb.app.state.value.screen-automatic", snapshot.valueKeyAt(1))
        assertEquals("", StateSnapshot.EMPTY.packed())
    }
}
