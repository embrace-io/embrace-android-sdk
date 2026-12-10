package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.model.StateKeys
import io.embrace.android.embracesdk.internal.state.model.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

internal class StateSnapshotTest {

    @Test
    fun `the packed form joins each state's value in the order the states got their first value`() {
        val snapshot = StateSnapshot.EMPTY
            .with(0, StateKeys("network"), StateValue.of("wifi", generated = false), 1, 10)
            .with(1, StateKeys("screen-automatic"), StateValue.of("Initializing", generated = true), 2, 11)
            .with(0, StateKeys("network"), StateValue.of("none", generated = false), 3, 12)

        assertEquals("network=none;screen-automatic~Initializing", snapshot.packed())
        assertEquals(3, snapshot.sequence)
        assertEquals(12, snapshot.recordedAtMs)
    }

    @Test
    fun `separators inside a value are escaped`() {
        val snapshot = StateSnapshot.EMPTY
            .with(0, StateKeys("screen"), StateValue.of("""a;b=c~d\e""", generated = false), 1, 10)

        assertEquals("""screen=a\;b\=c\~d\\e""", snapshot.packed())
    }

    @Test
    fun `the packed text is put together once and shared`() {
        val snapshot = StateSnapshot.EMPTY.with(0, StateKeys("network"), StateValue.of("wifi", generated = false), 1, 10)

        assertSame(snapshot.packed(), snapshot.packed())
    }

    @Test
    fun `a snapshot is not changed by the one made from it`() {
        val first = StateSnapshot.EMPTY.with(0, StateKeys("network"), StateValue.of("wifi", generated = false), 1, 10)
        val second = first.with(0, first.keysAt(0), StateValue.of("none", generated = false), 2, 11)

        assertEquals("wifi", first.valueOf("network")?.text)
        assertEquals("none", second.valueOf("network")?.text)
        assertNull(first.valueOf("screen"))
        assertEquals("", StateSnapshot.EMPTY.packed())
    }
}
