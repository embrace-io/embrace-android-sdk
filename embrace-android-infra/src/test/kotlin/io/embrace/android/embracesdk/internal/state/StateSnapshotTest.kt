package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSnapshotTest {

    @Test
    fun `the packed form joins every value in first-seen order, marks generated values and escapes separators`() {
        val snapshot = StateSnapshot.EMPTY
            .withNewState(1, "screen", "Initializing", true)
            .withNewState(2, "network", "a;b=c~d\\e", false)
        assertEquals("screen~Initializing;network=a\\;b\\=c\\~d\\\\e", snapshot.packed)
        assertSame(snapshot.packed, snapshot.packed)
        assertEquals("2", snapshot.seqAsText)
    }

    @Test
    fun `the packed form has no length cap of its own, only each value is cut`() {
        var snapshot = StateSnapshot.EMPTY
        repeat(10) { snapshot = snapshot.withNewState(it + 1L, "state-$it", StateText.cutValue("v".repeat(3000)), false) }
        assertEquals(10 * ("state-0=".length + StateText.MAX_VALUE_LENGTH) + 9, snapshot.packed.length)
    }

    @Test
    fun `a copy for a change leaves the snapshot it came from as it was`() {
        val first = StateSnapshot.EMPTY.withNewState(1, "network", "wifi", false)
        val second = first.withValueAt(2, 0, "none", false)
        assertEquals("wifi", first.value(0))
        assertEquals(1L, first.seq)
        assertEquals("none", second.value(0))
        assertTrue(second.holds(0, "none", false))
        assertFalse(second.holds(0, "none", true))
    }

    @Test
    fun `the plain form writes an attribute for each state, and a type beside a generated value`() {
        val snapshot = StateSnapshot.of(3, listOf("screen", "network"), listOf("Init", "wifi"), listOf(true, false))
        val start = LinkedHashMap<String, String>()
        snapshot.writeValues(start = true, sink = start::put)
        assertEquals(
            mapOf(
                "emb.app.state.value.screen" to "Init",
                "emb.app.state.value_type.screen" to "system",
                "emb.app.state.value.network" to "wifi",
            ),
            start,
        )
        val end = LinkedHashMap<String, String>()
        val later = snapshot.withValueAt(4, 1, "none", false).withNewState(5, "power", "low", false)
        snapshot.writeEndValuesThatDiffer(later, end::put)
        assertEquals(mapOf("emb.app.state.end_value.network" to "none", "emb.app.state.end_value.power" to "low"), end)
    }

    @Test
    fun `a value is cut to its limit without splitting a surrogate pair, and a name is checked`() {
        val long = "x".repeat(1996) + "😀" + "y".repeat(10)
        val cut = StateText.cutValue(long)
        assertTrue(cut.endsWith("..."))
        assertTrue(cut.length <= StateText.MAX_VALUE_LENGTH)
        assertFalse(Character.isHighSurrogate(cut[cut.length - 4]))
        assertEquals("short", StateText.cutValue("short"))
        assertTrue(StateText.isValidName("screen-automatic"))
        assertFalse(StateText.isValidName("Screen"))
        assertFalse(StateText.isValidName("a.b"))
        assertFalse(StateText.isValidName(""))
    }
}
