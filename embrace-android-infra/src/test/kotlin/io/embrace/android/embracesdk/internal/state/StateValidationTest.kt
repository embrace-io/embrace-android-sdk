package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateValidationTest {

    @Test
    fun `state name accepts lower case letters digits and hyphens within 1 to 100 chars`() {
        assertTrue(StateValidation.isValidStateName("a"))
        assertTrue(StateValidation.isValidStateName("network"))
        assertTrue(StateValidation.isValidStateName("screen-automatic"))
        assertTrue(StateValidation.isValidStateName("state-0123456789"))
        assertTrue(StateValidation.isValidStateName("a".repeat(100)))
    }

    @Test
    fun `state name rejects empty overlong uppercase and invalid characters`() {
        assertFalse(StateValidation.isValidStateName(""))
        assertFalse(StateValidation.isValidStateName("a".repeat(101)))
        assertFalse(StateValidation.isValidStateName("Network"))
        assertFalse(StateValidation.isValidStateName("screen_automatic"))
        assertFalse(StateValidation.isValidStateName("screen.automatic"))
        assertFalse(StateValidation.isValidStateName("has space"))
    }

    @Test
    fun `normalize declared keys strips reserved stems blank keys duplicates and keeps first seven`() {
        val longBase = "k".repeat(997)
        val keys = listOf(
            "emb.app.state",
            "emb.app.state.seq",
            "emb.state",
            "emb.state.network",
            "",
            "   ",
            " ".repeat(1005),
            "${longBase}aaaa",
            "${longBase}bbbb",
            "k2",
            "k3",
            "k4",
            "k5",
            "k6",
            "k7",
            "k8",
        )
        val normalized = StateValidation.normalizeDeclaredKeys(keys)
        assertEquals(
            listOf("$longBase...", "k2", "k3", "k4", "k5", "k6", "k7"),
            normalized.toList(),
        )
    }

    @Test
    fun `filter change attributes keeps declared truncated keys with first winning on collision`() {
        val longBase = "a".repeat(997)
        val declared = StateValidation.normalizeDeclaredKeys(listOf("${longBase}1111", "ok"))
        val raw = linkedMapOf(
            "" to "ignored",
            "   " to "ignored",
            "undeclared" to "ignored",
            "${longBase}first" to "v1",
            "${longBase}second" to "v2",
            "ok" to "v".repeat(2050),
        )
        val filtered = StateValidation.filterChangeAttributes(raw, declared)
        assertEquals(2, filtered.size)
        assertEquals("v1", filtered["$longBase..."])
        assertEquals("${"v".repeat(1997)}...", filtered["ok"])
    }

    @Test
    fun `truncate state value preserves surrogate pairs at the boundary`() {
        val surrogate = "\uD83D\uDE00"
        val exact = "a".repeat(1996) + surrogate + "tail"
        val cut = StateValidation.truncateStateValue(exact)
        assertEquals("a".repeat(1996) + "...", cut)
        assertFalse(Character.isHighSurrogate(cut[cut.length - 4]))
    }

    @Test
    fun `packed string escapes special delimiters and marks system values with tilde`() {
        val entries = arrayOf(
            StateEntry("network", "wi=fi;a~b\\c", isSystem = false),
            StateEntry("screen-automatic", "Initializing", isSystem = true),
        )
        assertEquals(
            "network=wi\\=fi\\;a\\~b\\\\c;screen-automatic~Initializing",
            StateValidation.buildPackedString(entries),
        )
    }

    @Test
    fun `saturating add clamps at 32 bit max`() {
        assertEquals(Int.MAX_VALUE, StateValidation.saturatingAdd(Int.MAX_VALUE - 5, 10))
        assertEquals(Int.MAX_VALUE, StateValidation.saturatingAdd(Int.MAX_VALUE, 1))
        assertEquals(42, StateValidation.saturatingAdd(42, -5))
    }
}
