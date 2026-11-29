package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Several threads report changes of several states while reader threads look at the current snapshot.
 *
 * Each writer thread owns two states and sets the left to `k`, then the right to `k`. Every `k` is new, so the sum of all values in a
 * snapshot equals the number of changes made up to that snapshot, which must be its sequence number.
 */
internal class StateRecorderConcurrencyTest {

    private lateinit var recorder: StateRecorder
    private lateinit var replay: FakeStateReplay
    private lateinit var log: MutableList<Pair<Int, JournalRecord>>
    private lateinit var declarations: List<Pair<StateDeclaration, StateDeclaration>>

    @Before
    fun setUp() {
        replay = FakeStateReplay()
        log = Collections.synchronizedList(mutableListOf())
        recorder = StateRecorder(FakeClock(), StateCounter.NONE, replay, globalLimit = Int.MAX_VALUE)
        declarations = (0 until WRITERS).map { writer ->
            val left = StateDeclaration.create("left-$writer", Int.MAX_VALUE)
            val right = StateDeclaration.create("right-$writer", Int.MAX_VALUE)
            recorder.onDeclaration(left)
            recorder.onDeclaration(right)
            left to right
        }
    }

    private fun runWriters(whileRunning: () -> Unit = {}): List<String> {
        val start = CountDownLatch(1)
        val writersDone = AtomicBoolean(false)
        val failures = Collections.synchronizedList(mutableListOf<String>())
        val readers = (0 until READERS).map {
            thread {
                start.await()
                while (!writersDone.get()) {
                    checkConsistent(recorder.current())?.let(failures::add)
                }
                checkConsistent(recorder.current())?.let(failures::add)
            }
        }
        val writers = declarations.map { (left, right) ->
            thread {
                start.await()
                for (k in 1..CHANGES_PER_STATE) {
                    recorder.onUpdate(StateUpdate(left, StateValue.of(k.toString()), 0L))
                    recorder.onUpdate(StateUpdate(right, StateValue.of(k.toString()), 0L))
                }
            }
        }
        start.countDown()
        whileRunning()
        writers.forEach { it.join(JOIN_MS) }
        writersDone.set(true)
        readers.forEach { it.join(JOIN_MS) }
        return failures
    }

    /**
     * The left state of a pair is set first, so it equals the right or is one ahead. A snapshot mixing values from different points in
     * time would break that, or the sum.
     */
    private fun checkConsistent(snapshot: StateSnapshot): String? {
        var sum = 0L
        for (writer in 0 until WRITERS) {
            val left = snapshot.valueOf("left-$writer")?.text?.toLong() ?: 0L
            val right = snapshot.valueOf("right-$writer")?.text?.toLong() ?: 0L
            if (left != right && left != right + 1) {
                return "writer $writer: left $left right $right at ${snapshot.seq}"
            }
            sum += left + right
        }
        return if (sum != snapshot.seq) "sum $sum is not the number ${snapshot.seq}" else null
    }

    @Test
    fun `changes from several threads get distinct numbers and no reader sees a mixed snapshot`() {
        val journal = FakeStateJournal(log = log)
        recorder.beginJournal(journal, 0L)
        val failures = runWriters()
        recorder.endJournal()

        assertTrue(failures.toString(), failures.isEmpty())
        val total = WRITERS * CHANGES_PER_STATE * 2L
        assertEquals(total, recorder.current().seq)
        assertEquals((1..total).toList(), journal.changes.map { it.seq })
    }

    @Test
    fun `the journal lists changes in number order and the replay receives them in that order`() {
        val journal = FakeStateJournal(log = log)
        recorder.beginJournal(journal, 0L)
        runWriters()
        recorder.endJournal()

        val seqs = journal.changes.map { it.seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.distinct(), seqs)
        assertEquals(seqs, replay.changes.map { it.change.seq })
        assertTrue(replay.changes.all { it.snapshot.seq == it.change.seq })
        // each journal change is the next value its state held
        val last = HashMap<String, Long>()
        for (change in journal.changes) {
            val value = change.value.text.toLong()
            assertEquals(change.name, (last[change.name] ?: 0L) + 1, value)
            last[change.name] = value
        }
    }

    @Test
    fun `a snapshot taken at any moment matches the state after exactly one change`() {
        val journal = FakeStateJournal(log = log)
        recorder.beginJournal(journal, 0L)
        val seen = Collections.synchronizedList(mutableListOf<StateSnapshot>())
        val failures = runWriters {
            repeat(SAMPLES) { seen.add(recorder.current()) }
        }
        recorder.endJournal()

        assertTrue(failures.toString(), failures.isEmpty())
        val bySeq = replay.changes.associate { it.change.seq to it.snapshot }
        for (snapshot in seen.filter { it.seq > 0 }) {
            val recorded = bySeq.getValue(snapshot.seq)
            assertEquals(recorded.packed, snapshot.packed)
        }
    }

    @Test
    fun `switching journals with changes in flight loses and repeats no change`() {
        val first = FakeStateJournal(id = 0, log = log)
        recorder.beginJournal(first, 0L)
        val journals = mutableListOf(first)
        val failures = runWriters {
            for (id in 1..SWITCHES) {
                val next = FakeStateJournal(id = id, log = log)
                recorder.switchJournal(next, id.toLong())
                journals.add(next)
                Thread.yield()
            }
        }
        recorder.endJournal()
        assertTrue(failures.toString(), failures.isEmpty())

        var expectedNext = 1L
        for (journal in journals) {
            val open = journal.opens.single()
            assertTrue(open.notInSessionCounts.isEmpty())
            assertEquals(expectedNext - 1, open.seq)
            val seqs = journal.changes.map { it.seq }
            assertEquals((expectedNext until expectedNext + seqs.size).toList(), seqs)
            val close = journal.closes.single()
            assertEquals(expectedNext + seqs.size - 1, close.lastSeq)
            expectedNext = close.lastSeq + 1
        }
        assertEquals(WRITERS * CHANGES_PER_STATE * 2L + 1, expectedNext)
    }

    @Test
    fun `opening and ending journals with changes in flight accounts for every change`() {
        val journals = mutableListOf<FakeStateJournal>()
        val failures = runWriters {
            for (id in 0 until SWITCHES) {
                val journal = FakeStateJournal(id = id, log = log)
                recorder.beginJournal(journal, id.toLong())
                journals.add(journal)
                Thread.yield()
                recorder.endJournal()
                Thread.yield()
            }
        }
        val last = FakeStateJournal(id = SWITCHES, log = log)
        recorder.beginJournal(last, 0L)
        journals.add(last)
        recorder.endJournal()
        assertTrue(failures.toString(), failures.isEmpty())

        var previousLast = 0L
        for (journal in journals) {
            val open = journal.opens.single()
            val counts = open.notInSessionCounts.values.sum()
            assertEquals(previousLast, open.seq - counts)
            val seqs = journal.changes.map { it.seq }
            assertEquals(((open.seq + 1)..(open.seq + seqs.size)).toList(), seqs)
            previousLast = journal.closes.single().lastSeq
        }
        assertEquals(WRITERS * CHANGES_PER_STATE * 2L, previousLast)
    }

    @Test
    fun `a limit refuses the same number of changes regardless of thread interleaving`() {
        val limited = StateRecorder(FakeClock(), StateCounter.NONE, null, globalLimit = Int.MAX_VALUE)
        val declaration = StateDeclaration.create("limited", LIMIT)
        limited.onDeclaration(declaration)
        val journal = FakeStateJournal(log = log)
        limited.beginJournal(journal, 0L)
        val threads = (0 until WRITERS).map { writer ->
            thread {
                for (k in 0 until CHANGES_PER_STATE) {
                    limited.onUpdate(StateUpdate(declaration, StateValue.of("$writer-$k"), 0L))
                }
            }
        }
        threads.forEach { it.join(JOIN_MS) }
        limited.endJournal()

        val total = WRITERS * CHANGES_PER_STATE
        assertEquals(LIMIT, journal.changes.size)
        assertEquals(1, journal.limits.size)
        val close = journal.closes.single()
        assertEquals(total.toLong(), close.lastSeq)
        assertEquals(total - LIMIT, close.droppedChanges)
        assertEquals(total - LIMIT, close.states.single().count)
        assertEquals((1L..LIMIT).toList(), journal.changes.map { it.seq })
    }

    private companion object {
        const val WRITERS = 6
        const val READERS = 3
        const val CHANGES_PER_STATE = 400
        const val SAMPLES = 2000
        const val SWITCHES = 40
        const val LIMIT = 150
        val JOIN_MS = TimeUnit.SECONDS.toMillis(30)
    }
}
