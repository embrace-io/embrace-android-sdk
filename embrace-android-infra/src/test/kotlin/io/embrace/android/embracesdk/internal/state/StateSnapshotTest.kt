package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class StateSnapshotTest {

    @Test
    fun `a log that reads the text while another log is building it does not wait`() {
        val building = CountDownLatch(1)
        val release = CountDownLatch(1)
        val snapshot =
            StateSnapshot(1, HoldingFirstWalk(listOf(StateEntry("network", "wifi", false)), building, release), 0)
        val builder = Thread { snapshot.packed }
        builder.start()
        assertTrue(building.await(WAIT_SECONDS, TimeUnit.SECONDS))

        val read = CountDownLatch(1)
        var packed: String? = null
        Thread {
            packed = snapshot.packed
            read.countDown()
        }.start()
        val readWhileBuilding = read.await(WAIT_SECONDS, TimeUnit.SECONDS)
        release.countDown()
        builder.join(WAIT_SECONDS * 1_000)

        assertTrue(readWhileBuilding)
        assertEquals("network=wifi", packed)
    }

    @Test
    fun `once built the text is shared by every later read`() {
        val snapshot =
            StateSnapshot(2, listOf(StateEntry("network", "wifi", false), StateEntry("screen", "Main", true)), 0)

        assertSame(snapshot.packed, snapshot.packed)
        assertSame(snapshot.plain, snapshot.plain)
    }

    /**
     * Holds the first thread that walks it until [release], once [entered] has said it began.
     */
    private class HoldingFirstWalk(
        private val entries: List<StateEntry>,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : AbstractList<StateEntry>() {
        private val first = AtomicBoolean(true)

        override val size: Int
            get() = entries.size

        override fun get(index: Int): StateEntry = entries[index]

        override fun iterator(): Iterator<StateEntry> {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                release.await(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            return entries.iterator()
        }
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
