package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSnapshotTest {

    @Test
    fun `state values are equal only when text and generated flag both match`() {
        assertEquals(StateValue("a"), StateValue("a"))
        assertEquals(StateValue("a", generated = true), StateValue("a", generated = true))
        assertEquals(StateValue("a").hashCode(), StateValue("a").hashCode())
        assertNotEquals(StateValue("a"), StateValue("b"))
        assertNotEquals(StateValue("a"), StateValue("a", generated = true))
    }

    @Test
    fun `with returns a new snapshot and leaves the original as it was`() {
        val first = StateSnapshot.EMPTY.with(1, "network", StateValue("wifi"))
        val second = first.with(2, "network", StateValue("cell"))

        assertEquals(0L, StateSnapshot.EMPTY.seq)
        assertTrue(StateSnapshot.EMPTY.isEmpty())
        assertEquals(1L, first.seq)
        assertEquals(StateValue("wifi"), first.valueOf("network"))
        assertEquals(2L, second.seq)
        assertEquals(StateValue("cell"), second.valueOf("network"))
    }

    @Test
    fun `states keep the order they first got a value and replacing keeps the position`() {
        val snapshot = StateSnapshot.EMPTY
            .with(1, "b", StateValue("1"))
            .with(2, "a", StateValue("2"))
            .with(3, "b", StateValue("3"))

        assertEquals(2, snapshot.size)
        assertEquals(listOf("b", "a"), List(snapshot.size) { snapshot.name(it) })
        assertEquals(StateValue("3"), snapshot.value(0))
        assertEquals(StateValue("2"), snapshot.value(1))
        assertEquals(3L, snapshot.seq)
    }

    @Test
    fun `the empty snapshot packs to the empty string`() {
        assertEquals("", StateSnapshot.EMPTY.packed)
    }

    @Test
    fun `packed joins name and value pairs and marks generated values`() {
        val snapshot = StateSnapshot.EMPTY
            .with(1, "network", StateValue("wifi"))
            .with(2, "screen", StateValue("home", generated = true))
        assertEquals("network=wifi;screen~home", snapshot.packed)
    }

    @Test
    fun `packed escapes separators inside names and values`() {
        val snapshot = StateSnapshot.EMPTY
            .with(1, "a;b=c~d\\e", StateValue("x;y=z~w\\v"))
            .with(2, "n", StateValue("p", generated = true))
        assertEquals("a\\;b\\=c\\~d\\\\e=x\\;y\\=z\\~w\\\\v;n~p", snapshot.packed)
    }

    @Test
    fun `packed is built once`() {
        val snapshot = StateSnapshot.EMPTY.with(1, "network", StateValue("wifi"))
        assertSame(snapshot.packed, snapshot.packed)
    }

    @Test
    fun `of builds a snapshot in the order given and lookups find states by name`() {
        val snapshot = StateSnapshot.of(
            7,
            listOf("b" to StateValue("1"), "a" to StateValue("2", generated = true)),
        )

        assertEquals(7L, snapshot.seq)
        assertEquals(0, snapshot.indexOf("b"))
        assertEquals(1, snapshot.indexOf("a"))
        assertEquals(-1, snapshot.indexOf("missing"))
        assertEquals(StateValue("2", generated = true), snapshot.valueOf("a"))
        assertNull(snapshot.valueOf("missing"))
        assertFalse(snapshot.isEmpty())
    }

    @Test
    fun `keys of a state are built from its name`() {
        val keys = StateSnapshot.of(1, listOf("network" to StateValue("wifi"))).keys(0)

        assertEquals("network", keys.name)
        assertEquals("emb.app.state.value.network", keys.value)
        assertEquals("emb.app.state.value_type.network", keys.valueType)
        assertEquals("emb.app.state.end_value.network", keys.endValue)
        assertEquals("emb.app.state.end_value_type.network", keys.endValueType)
        assertEquals("emb.app.state.stale.network", keys.stale)
    }
}
