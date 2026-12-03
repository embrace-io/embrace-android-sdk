package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateWindowTest {

    @Test
    fun `lookup that began before its slots were reused finds nothing rather than a later snapshot`() {
        val window = StateWindow()
        val snapshots = snapshots(3 * StateLimits.WINDOW_SIZE)
        // the lookup starts from the tenth snapshot, and by the time it reads the slots behind it the writer has been
        // round the window twice more
        val startedFrom = snapshots[9]
        snapshots.forEach(window::add)

        assertNull(window.at(startedFrom, startedFrom.recordedAtMs - 3))
        // the snapshot it started from still answers for its own moment and later
        assertEquals(startedFrom.sequence, window.at(startedFrom, startedFrom.recordedAtMs)?.sequence)
    }

    @Test
    fun `lookup from the newest snapshot reaches back as far as the window holds and no further`() {
        val window = StateWindow()
        val snapshots = snapshots(3 * StateLimits.WINDOW_SIZE)
        snapshots.forEach(window::add)
        val newest = snapshots.last()
        val oldestKept = snapshots[snapshots.size - StateLimits.WINDOW_SIZE]

        assertEquals(oldestKept.sequence, window.at(newest, oldestKept.recordedAtMs)?.sequence)
        assertNull(window.at(newest, oldestKept.recordedAtMs - 1))
    }

    /** Snapshots numbered from 1, each recorded a millisecond after the one before. */
    private fun snapshots(count: Int): List<StateSnapshot> {
        val declaration = StateDeclaration("network", StateLimits.DEFAULT_CHANGE_LIMIT, emptyList(), null)
        var last = StateSnapshot.EMPTY.withState(declaration, 1, FIRST_RECORDED_AT_MS, "value-1", false)
        return listOf(last) + (2..count).map { number ->
            last.withValue(0, number.toLong(), FIRST_RECORDED_AT_MS + number - 1, "value-$number", false).also { last = it }
        }
    }

    private companion object {
        const val FIRST_RECORDED_AT_MS = 1_000L
    }
}
