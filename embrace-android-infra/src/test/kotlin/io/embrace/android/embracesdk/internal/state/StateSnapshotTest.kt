package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateSnapshotTest {

    private val network = StateKeys("network")
    private val screen = StateKeys("screen-automatic")

    @Test
    fun `a copy holds the new value and leaves the original untouched`() {
        val first = StateSnapshot.EMPTY.with(network, -1, StateValue("wifi"), 1, 100)
        val second = first.with(screen, first.indexOf("screen-automatic"), StateValue("Initializing", true), 2, 200)
        val third = second.with(network, second.indexOf("network"), StateValue("none"), 3, 300)

        assertTrue(StateSnapshot.EMPTY.isEmpty())
        assertEquals(0L, StateSnapshot.EMPTY.sequence)
        assertEquals("wifi", first.valueOf("network")?.text)
        assertNull(first.valueOf("screen-automatic"))
        assertEquals("wifi", second.valueOf("network")?.text)
        assertEquals("none", third.valueOf("network")?.text)
        assertEquals(listOf("network", "screen-automatic"), (0 until third.size).map(third::nameAt))
        assertEquals(3L, third.sequence)
        assertEquals(300L, third.recordedAtMs)

        // the untouched state still points at the same value object as in the earlier snapshot
        assertSame(second.valueOf("screen-automatic"), third.valueOf("screen-automatic"))
        assertNotSame(second.valueOf("network"), third.valueOf("network"))
    }

    @Test
    fun `values are packed in first-reported order with generated values marked and separators escaped`() {
        var snapshot = StateSnapshot.EMPTY.with(screen, -1, StateValue("Initializing", true), 1, 1)
        snapshot = snapshot.with(network, -1, StateValue("wifi"), 2, 2)
        assertEquals("screen-automatic~Initializing;network=wifi", snapshot.packed)
        assertEquals("2", snapshot.sequenceText)
        assertSame(snapshot.packed, snapshot.packed)

        val awkward = StateSnapshot.EMPTY.with(StateKeys("a"), -1, StateValue("x;y=z~w\\v"), 1, 1)
        assertEquals("a=x\\;y\\=z\\~w\\\\v", awkward.packed)
        assertEquals("", StateSnapshot.EMPTY.packed)
    }

    @Test
    fun `keys for a state end with its name`() {
        assertEquals("emb.app.state.value.network", network.value)
        assertEquals("emb.app.state.value_type.network", network.valueType)
        assertEquals("emb.app.state.end_value.network", network.endValue)
        assertEquals("emb.app.state.end_value_type.network", network.endValueType)
        assertEquals("emb.app.state.stale.network", network.stale)
    }

    @Test
    fun `values match only on the same text and the same origin`() {
        assertEquals(StateValue("unknown"), StateValue("unknown"))
        assertFalse(StateValue("unknown").sameAs("unknown", generated = true))
        assertFalse(StateValue("a") == StateValue("b"))
    }

    @Test
    fun `text is cut to the limit without splitting a surrogate pair`() {
        val long = "a".repeat(2500)
        val cut = cutStateText(long)
        assertEquals(2000, cut.length)
        assertEquals("a".repeat(1997) + "...", cut)

        // a pair that straddles the cut is dropped whole
        val straddling = "a".repeat(1996) + "😀" + "b".repeat(100)
        assertEquals("a".repeat(1996) + "...", cutStateText(straddling))

        // two values that only differ after the cut are the same value
        assertEquals(cutStateText(long + "x"), cutStateText(long + "y"))
    }

    @Test
    fun `state names allow only lower case letters digits and hyphens up to a hundred characters`() {
        assertTrue(isValidStateName("network"))
        assertTrue(isValidStateName("screen-automatic"))
        assertTrue(isValidStateName("a".repeat(100)))
        assertTrue(isValidStateName("x9"))
        assertFalse(isValidStateName(""))
        assertFalse(isValidStateName("a".repeat(101)))
        assertFalse(isValidStateName("Network"))
        assertFalse(isValidStateName("net.work"))
        assertFalse(isValidStateName("net work"))
        assertFalse(isValidStateName("net_work"))
    }

    @Test
    fun `reserved keys are those under either stem`() {
        assertTrue(StateAttributes.isReserved("emb.app.state.new_value"))
        assertTrue(StateAttributes.isReserved("emb.app.state"))
        assertTrue(StateAttributes.isReserved("emb.state.anything"))
        assertTrue(StateAttributes.isReserved("emb.state"))
        assertFalse(StateAttributes.isReserved("emb.states"))
        assertFalse(StateAttributes.isReserved("smoothness.dropped_frames"))
    }
}
