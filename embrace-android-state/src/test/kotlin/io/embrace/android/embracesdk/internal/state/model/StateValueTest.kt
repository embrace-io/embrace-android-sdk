package io.embrace.android.embracesdk.internal.state.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

internal class StateValueTest {

    @Test
    fun `text at the limit is kept whole`() {
        val text = "a".repeat(2000)
        assertEquals(text, StateValue.of(text, generated = false).text)
    }

    @Test
    fun `text past the limit keeps its first 1997 characters and an ellipsis`() {
        val value = StateValue.of("a".repeat(1997) + "bcde", generated = false)
        assertEquals("a".repeat(1997) + "...", value.text)
    }

    @Test
    fun `truncation backs off by one char rather than leave a lone high surrogate`() {
        val pair = "😀"
        val value = StateValue.of("a".repeat(1996) + pair + "tail", generated = false)
        assertEquals("a".repeat(1996) + "...", value.text)
    }

    @Test
    fun `two values identical up to the limit are equal`() {
        val head = "a".repeat(2000)
        assertEquals(StateValue.of(head + "x", generated = false), StateValue.of(head + "y", generated = false))
    }

    @Test
    fun `a generated value differs from the same text given by the app`() {
        assertNotEquals(StateValue.of("unknown", generated = true), StateValue.of("unknown", generated = false))
    }
}
