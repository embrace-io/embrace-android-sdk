package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StateJournalContentsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var partDir: File

    @Before
    fun setUp() {
        partDir = folder.newFolder("part")
    }

    @Test
    fun `the top change number is the greatest among the opening, the last listed change, each limit's refusal and the close`() {
        assertEquals(4L, contents(opening(sequence = 4)).highestSequence)
        assertEquals(6L, contents(opening(sequence = 4), change(5), change(6)).highestSequence)
        assertEquals(9L, contents(opening(sequence = 4), change(5), limit("network", 1, 7), limit(null, 1, 9)).highestSequence)
        assertEquals(12L, contents(opening(sequence = 4), change(5), limit("network", 1, 7), close(lastSequence = 12)).highestSequence)
        assertEquals(0L, contents(opening(sequence = 0)).highestSequence)
    }

    @Test
    fun `the stamp lists each state's last listed value, the opening's states first and then each state as a change first names it`() {
        val stamp = stamp(
            opening(sequence = 3, values = mapOf("network" to value("wifi"), "screen" to value("Initializing", generated = true))),
            change(4, name = "power", text = "low"),
            change(5, name = "network", text = "none"),
            change(6, name = "thermal", text = "hot"),
        )!!

        assertEquals("network=none;screen~Initializing;power=low;thermal=hot", stamp.snapshot.packed())
        assertEquals(6L, stamp.snapshot.sequence)
        assertTrue(stamp.staleNames.isEmpty())
    }

    @Test
    fun `a journal that holds no value gives no stamp`() {
        assertNull(stamp(opening(sequence = 0)))
        assertNull(stamp(opening(sequence = 0), limit("network", 0, 1)))
    }

    @Test
    fun `a state past its own limit is marked and one named only in a limit record is not on the stamp`() {
        val stamp = stamp(
            opening(sequence = 1, values = mapOf("screen" to value("Home"))),
            change(2, name = "network", text = "wifi"),
            limit("network", 1, 3),
            limit("power", 0, 4),
        )!!

        assertEquals("screen=Home;network=wifi", stamp.snapshot.packed())
        assertEquals(setOf("network"), stamp.staleNames)
        assertEquals(4L, stamp.snapshot.sequence)
    }

    @Test
    fun `all states that have a listed value are marked after the cross-state limit is hit and when the journal shows it stopped`() {
        val pastGlobalLimit = stamp(
            opening(sequence = 1, values = mapOf("screen" to value("Home"))),
            change(2, name = "network", text = "wifi"),
            limit(null, 1, 3),
        )!!
        assertEquals(setOf("screen", "network"), pastGlobalLimit.staleNames)

        val writer = journalWriter(partDir, maxRecordBytes = 120)
        writer.append(opening(sequence = 1, values = mapOf("screen" to value("Home"))), null)
        writer.append(change(2, name = "network", text = "wifi"), null)
        writer.append(change(3, name = "power", text = "x".repeat(200)), null)
        val stopped = read().lastListedValues()!!
        assertEquals(setOf("screen", "network"), stopped.staleNames)
        assertEquals("screen=Home;network=wifi", stopped.snapshot.packed())
    }

    @Test
    fun `a journal lacking both a close and a stop record marks no state for the cut`() {
        val stamp = stamp(
            opening(sequence = 1, values = mapOf("screen" to value("Home"))),
            change(2, name = "network", text = "wifi"),
        )!!

        assertTrue(stamp.staleNames.isEmpty())
    }

    private fun stamp(vararg records: StateJournalRecord): DeadProcessStamp? = contents(*records).lastListedValues()

    private fun contents(vararg records: StateJournalRecord): StateJournalContents {
        journalFile(partDir).delete()
        val writer = journalWriter(partDir)
        records.forEach { writer.append(it, null) }
        writer.close()
        return read()
    }

    private fun read(): StateJournalContents {
        val reader = StateJournalReader(FakeErrorHandler(throwOnSdkError = false))
        return (reader.read(partSource(partDir)) as StateJournalReadResult.Read).contents
    }
}
