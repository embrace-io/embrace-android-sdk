package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateRulesTest {

    @Test
    fun `a value of the limit's length is left alone`() {
        val value = "a".repeat(2_000)
        assertEquals(value, cutStateValue(value))
    }

    @Test
    fun `a value past the limit is cut to leave room for an ellipsis`() {
        val cut = cutStateValue("a".repeat(2_001))
        assertEquals("a".repeat(1_997) + "...", cut)
        assertEquals(2_000, cut.length)
    }

    @Test
    fun `truncation does not break a surrogate pair in two`() {
        val value = "a".repeat(1_996) + "😀" + "b".repeat(10)
        assertEquals("a".repeat(1_996) + "...", cutStateValue(value))
    }

    @Test
    fun `values differing only beyond the length limit are equal after truncation`() {
        val common = "a".repeat(2_000)
        assertEquals(cutStateValue(common + "x"), cutStateValue(common + "yz"))
    }

    @Test
    fun `a state name of one to a hundred allowed characters is valid`() {
        assertTrue(isValidStateName("a"))
        assertTrue(isValidStateName("network-state-2"))
        assertTrue(isValidStateName("0-9"))
        assertTrue(isValidStateName("a".repeat(100)))
    }

    @Test
    fun `a state name outside the allowed characters or length is invalid`() {
        assertFalse(isValidStateName(""))
        assertFalse(isValidStateName("a".repeat(101)))
        assertFalse(isValidStateName("Network"))
        assertFalse(isValidStateName("a.b"))
        assertFalse(isValidStateName("a_b"))
        assertFalse(isValidStateName("a b"))
        assertFalse(isValidStateName("a\nb"))
    }

    @Test
    fun `attribute keys under the state stems are reserved`() {
        assertTrue(isReservedStateAttributeKey("emb.app.state"))
        assertTrue(isReservedStateAttributeKey("emb.app.state.anything"))
        assertTrue(isReservedStateAttributeKey("emb.state"))
        assertTrue(isReservedStateAttributeKey("emb.state.anything"))
    }

    @Test
    fun `other attribute keys are not reserved`() {
        assertFalse(isReservedStateAttributeKey("emb.app.statex"))
        assertFalse(isReservedStateAttributeKey("emb.states"))
        assertFalse(isReservedStateAttributeKey("emb.type"))
        assertFalse(isReservedStateAttributeKey("smoothness.dropped_frames"))
    }
}
