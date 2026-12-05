package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSnapshotTest {

    @Test
    fun `the empty snapshot holds no value and number 0`() {
        assertTrue(StateSnapshot.EMPTY.isEmpty)
        assertEquals(0L, StateSnapshot.EMPTY.seq)
        assertEquals("", StateSnapshot.EMPTY.packed())
        assertNull(StateSnapshot.EMPTY.valueOf("network"))
    }

    @Test
    fun `a copy with a new value leaves the snapshot it was made from as it was`() {
        val first = StateSnapshot.EMPTY.withValue(1, "network", StateValue("wifi", false))
        val second = first.withValue(2, "network", StateValue("none", false))
        assertEquals(StateValue("wifi", false), first.valueOf("network"))
        assertEquals(StateValue("none", false), second.valueOf("network"))
        assertEquals(1L, first.seq)
        assertEquals(2L, second.seq)
    }

    @Test
    fun `states keep the order they were first given a value in`() {
        val snapshot = StateSnapshot.EMPTY
            .withValue(1, "screen-automatic", StateValue("Initializing", true))
            .withValue(2, "network", StateValue("unknown", false))
            .withValue(3, "screen-automatic", StateValue("Home", false))
        assertEquals(listOf("screen-automatic", "network"), (0 until snapshot.size).map(snapshot::nameAt))
        assertEquals("screen-automatic=Home;network=unknown", snapshot.packed())
    }

    @Test
    fun `the packed form marks a generated value and escapes the reserved characters`() {
        val snapshot = StateSnapshot.EMPTY
            .withValue(1, "screen-automatic", StateValue("Initializing", true))
            .withValue(2, "custom", StateValue("a;b=c~d\\e", false))
        assertEquals("screen-automatic~Initializing;custom=a\\;b\\=c\\~d\\\\e", snapshot.packed())
    }

    @Test
    fun `the packed form is put together once and shared`() {
        val snapshot = StateSnapshot.EMPTY.withValue(1, "network", StateValue("wifi", false))
        assertSame(snapshot.packed(), snapshot.packed())
    }

    @Test
    fun `plain attributes emit the system type key ahead of a generated value`() {
        val snapshot = StateSnapshot.EMPTY
            .withValue(1, "network", StateValue("wifi", false))
            .withValue(2, "screen-automatic", StateValue("Initializing", true))
        val attributes = mutableListOf<Pair<String, String>>()
        snapshot.forEachPlainAttribute { key, value -> attributes.add(key to value) }
        assertEquals(
            listOf(
                "emb.app.state.value.network" to "wifi",
                "emb.app.state.value_type.screen-automatic" to "system",
                "emb.app.state.value.screen-automatic" to "Initializing",
            ),
            attributes,
        )
    }

    @Test
    fun `snapshots of the same states share their names`() {
        val first = StateSnapshot.EMPTY.withValue(1, "network", StateValue("wifi", false))
        val second = first.withValue(2, "network", StateValue("none", false))
        assertSame(first.valueKeyAt(0), second.valueKeyAt(0))
    }
}
