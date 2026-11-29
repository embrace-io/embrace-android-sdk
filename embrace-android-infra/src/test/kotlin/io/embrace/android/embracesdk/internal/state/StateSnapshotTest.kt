package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSnapshotTest {

    @Test
    fun `the empty snapshot has no values and no packed text`() {
        val snapshot = StateSnapshot.EMPTY
        assertTrue(snapshot.isEmpty())
        assertEquals(0L, snapshot.seq)
        assertEquals("", snapshot.packed)
        assertTrue(snapshot.plain.isEmpty())
    }

    @Test
    fun `the packed form joins states in order and marks a generated value`() {
        val snapshot = StateSnapshot.of(
            3,
            listOf(
                "first" to StateValue.of("one"),
                "second" to StateValue.of("two", system = true),
            ),
        )
        assertEquals("first=one;second~two", snapshot.packed)
    }

    @Test
    fun `the packed form escapes separators and markers in names and values`() {
        val snapshot = StateSnapshot.of(
            1,
            listOf(
                "a;b" to StateValue.of("x=y"),
                "c~d" to StateValue.of("p~q;r\\s", system = true),
                "e=f" to StateValue.of("\\"),
            ),
        )
        assertEquals("""a\;b=x\=y;c\~d~p\~q\;r\\s;e\=f=\\""", snapshot.packed)
    }

    @Test
    fun `the plain form has one entry per value and a type only for a generated one`() {
        val snapshot = StateSnapshot.of(
            1,
            listOf(
                "mine" to StateValue.of("v"),
                "ours" to StateValue.of("w", system = true),
            ),
        )
        assertEquals(
            mapOf(
                StateNames.VALUE_PREFIX + "mine" to "v",
                StateNames.VALUE_PREFIX + "ours" to "w",
                StateNames.VALUE_TYPE_PREFIX + "ours" to StateNames.SYSTEM,
            ),
            snapshot.plain,
        )
    }

    @Test
    fun `both forms are built once and shared`() {
        val snapshot = StateSnapshot.of(1, listOf("a" to StateValue.of("1")))
        assertSame(snapshot.packed, snapshot.packed)
        assertSame(snapshot.plain, snapshot.plain)
    }

    @Test
    fun `a value is cut to 2000 characters and the same text with a different origin is a different value`() {
        val long = "x".repeat(StateValue.MAX_VALUE_LENGTH + 50)
        assertEquals(StateValue.MAX_VALUE_LENGTH, StateValue.of(long).text.length)
        assertEquals(StateValue.of(long), StateValue.of(long + "different tail"))
        assertTrue(StateValue.of("a") != StateValue.of("a", system = true))
        assertNull(StateSnapshot.EMPTY.valueOf("a"))
    }
}
