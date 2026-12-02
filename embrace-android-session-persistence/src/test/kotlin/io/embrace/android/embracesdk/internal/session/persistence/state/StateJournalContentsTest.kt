package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateJournalContentsTest {

    @Test
    fun `the highest number is the opening's where nothing follows it`() {
        assertEquals(4L, contents(opening(seq = 4)).highestSeq)
    }

    @Test
    fun `the highest number is the last listed change's`() {
        assertEquals(6L, contents(changes = listOf(change(5, "network"), change(6, "network"))).highestSeq)
    }

    @Test
    fun `the highest number is a limit's first refused change where it is above the last listed`() {
        assertEquals(9L, contents(changes = listOf(change(1, "network")), limits = listOf(limit("network", 9))).highestSeq)
    }

    @Test
    fun `the highest number is the close's where it is above the rest`() {
        assertEquals(12L, contents(changes = listOf(change(1, "network")), close = close(12)).highestSeq)
    }

    @Test
    fun `no values means no crash stamp`() {
        assertNull(contents(opening(entries = emptyList())).crashStamp())
    }

    @Test
    fun `the crash stamp takes the latest value per state and the top sequence`() {
        val stamp = checkNotNull(
            contents(
                changes = listOf(change(1, "network", "cell"), change(2, "screen", "home"), change(3, "network", "none")),
                limits = listOf(limit(null, 7)),
            ).crashStamp(),
        )

        assertEquals(7L, stamp.snapshot.seq)
        assertEquals(
            listOf(StateEntry("network", "none", false), StateEntry("power", "normal", true), StateEntry("screen", "home", false)),
            stamp.snapshot.entries,
        )
    }

    @Test
    fun `a per state limit record marks that state stale`() {
        val stamp = checkNotNull(contents(limits = listOf(limit("network", 3))).crashStamp())
        assertEquals(setOf("network"), stamp.staleNames)
    }

    @Test
    fun `a per state limit in the close marks that state stale`() {
        val closedState = StateJournalRecord.ClosedState("power", 2, 0, 100, StateEntry("power", "low", false), 5)
        val stamp = checkNotNull(contents(close = close(5, listOf(closedState))).crashStamp())
        assertEquals(setOf("power"), stamp.staleNames)
    }

    @Test
    fun `a global limit marks every state stale`() {
        assertEquals(setOf("network", "power"), contents(limits = listOf(limit(null, 3))).crashStamp()?.staleNames)
        assertEquals(setOf("network", "power"), contents(close = close(3, globalLimit = 500)).crashStamp()?.staleNames)
    }

    @Test
    fun `a stopped journal marks every valued state stale`() {
        val stamp = checkNotNull(contents(limits = listOf(limit("screen", 3)), showsStop = true).crashStamp())
        assertEquals(setOf("network", "power"), stamp.staleNames)
    }

    @Test
    fun `a clean journal marks nothing stale`() {
        assertTrue(checkNotNull(contents(changes = listOf(change(1, "network"))).crashStamp()).staleNames.isEmpty())
    }

    private fun contents(
        opening: StateJournalRecord.Opening = opening(),
        changes: List<StateJournalRecord.Change> = emptyList(),
        limits: List<StateJournalRecord.Limit> = emptyList(),
        close: StateJournalRecord.Close? = null,
        showsStop: Boolean = false,
    ) = StateJournalContents(opening, changes, limits, close, showsStop, readFailed = false)

    private companion object {
        const val START_MS = 1_700_000_000_000L

        fun opening(
            seq: Long = 0,
            entries: List<StateEntry> =
                listOf(StateEntry("network", "wifi", false), StateEntry("power", "normal", true)),
        ) = StateJournalRecord.Opening("test-process", seq, START_MS, entries, emptyMap())

        fun change(seq: Long, name: String, value: String = "cell") =
            StateJournalRecord.Change(seq, START_MS + seq, name, value, false, emptyMap())

        fun limit(name: String?, seq: Long) = StateJournalRecord.Limit(name, 100, seq, START_MS + seq)

        fun close(
            lastSeq: Long,
            states: List<StateJournalRecord.ClosedState> = emptyList(),
            globalLimit: Int? = null,
        ) = StateJournalRecord.Close(lastSeq, 0, states, globalLimit)
    }
}
