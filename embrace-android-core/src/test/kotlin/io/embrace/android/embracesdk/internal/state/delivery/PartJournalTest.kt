package io.embrace.android.embracesdk.internal.state.delivery

import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class PartJournalTest {

    private val opening = JournalRecord.Opening(
        processIdentifier = "process-a",
        seq = 10,
        partStartMs = 1_000,
        values = listOf(JournalRecord.NamedValue("network", StateValue("wifi", false))),
        notInSessionCounts = emptyList(),
    )

    @Test
    fun `highest sequence considers opening, changes, limit records and close`() {
        assertEquals(10L, part(changes = emptyList()).highestSeq)
        assertEquals(12L, part(changes = listOf(change(12, "network", "none"))).highestSeq)
        assertEquals(14L, part(changes = listOf(change(12, "network", "none")), limits = listOf(limit("network", 14))).highestSeq)
        assertEquals(20L, part(close = JournalRecord.Close(20, 0, emptyList(), null)).highestSeq)
    }

    @Test
    fun `dead process stamp orders states by first appearance and uses the max seq`() {
        val stamp = checkNotNull(
            part(changes = listOf(change(11, "screen-automatic", "Home"), change(12, "network", "none"))).deadProcessStamp(),
        )
        assertEquals("network=none;screen-automatic=Home", stamp.snapshot.packed())
        assertEquals(12L, stamp.snapshot.seq)
        assertEquals(emptySet<String>(), stamp.staleNames)
    }

    @Test
    fun `a state past its own limit is marked, and every state with a value past the global limit`() {
        val changes = listOf(change(11, "screen-automatic", "Home"))
        assertEquals(setOf("network"), part(changes = changes, limits = listOf(limit("network", 12))).deadProcessStamp()?.staleNames)
        assertEquals(
            setOf("network", "screen-automatic"),
            part(changes = changes, limits = listOf(limit(null, 12))).deadProcessStamp()?.staleNames,
        )
        // names that appear only in limit records yield no value and no stale flag
        assertEquals(emptySet<String>(), part(changes = changes, limits = listOf(limit("power", 12))).deadProcessStamp()?.staleNames)
    }

    @Test
    fun `stopped journal flags all states that have values as stale`() {
        val stamp = part(changes = listOf(change(11, "screen-automatic", "Home")), stopped = true).deadProcessStamp()
        assertEquals(setOf("network", "screen-automatic"), stamp?.staleNames)
    }

    @Test
    fun `a journal that holds no value gives no stamp`() {
        val empty = PartJournal(
            JournalReadOutcome.Readable(ReadJournal(opening.copyWithNoValues(), emptyList(), emptyList(), null, false, false)),
        )
        assertNull(empty.deadProcessStamp())
        assertNull(PartJournal(JournalReadOutcome.Absent).deadProcessStamp())
    }

    private fun JournalRecord.Opening.copyWithNoValues() =
        JournalRecord.Opening(processIdentifier, 0, partStartMs, emptyList(), emptyList())

    private fun part(
        changes: List<JournalRecord.Change> = emptyList(),
        limits: List<JournalRecord.Limit> = emptyList(),
        close: JournalRecord.Close? = null,
        stopped: Boolean = false,
    ) = PartJournal(JournalReadOutcome.Readable(ReadJournal(opening, changes, limits, close, stopped, false)))

    private fun change(seq: Long, name: String, text: String) = JournalRecord.Change(seq, seq, name, StateValue(text, false), emptyMap())

    private fun limit(name: String?, seq: Long) = JournalRecord.Limit(name, 100, seq, seq)
}
