package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

internal class StateRecorderTest {

    private lateinit var rig: StateRig

    @Before
    fun setUp() {
        rig = StateRig()
    }

    private val recorder get() = rig.recorder

    private fun current() = recorder.snapshots.current()

    private fun valueOf(name: String): String? = current().valueOf(name)?.text

    @Test
    fun `sequence numbers start at one and increment with every change across all states`() {
        val a = rig.start("a")
        assertEquals(1L, current().seq)
        val b = rig.start("b")
        assertEquals(2L, current().seq)

        a.onStateChange("x", rig.clock.now())
        assertEquals(3L, current().seq)
        b.onStateChange("y", rig.clock.now())
        assertEquals(4L, current().seq)

        assertEquals("x", valueOf("a"))
        assertEquals("y", valueOf("b"))
    }

    @Test
    fun `an update that gives a state the value it holds takes no number`() {
        val a = rig.start("a")
        a.onStateChange("x", rig.clock.now())
        val seq = current().seq

        a.onStateChange("x", rig.clock.now())
        a.onStateChange("x", rig.clock.now())

        assertEquals(seq, current().seq)
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), rig.telemetry.appliedLimits)
    }

    @Test
    fun `a declaration whose name is invalid is refused and updates for that state are ignored`() {
        val bad = rig.start("Not Valid")
        bad.onStateChange("x", rig.clock.now())

        assertTrue(current().isEmpty())
        assertEquals(0L, current().seq)
        assertEquals(
            listOf(
                StateRecorder.DECLARATION_REFUSED,
                StateRecorder.UNDECLARED_UPDATE,
                StateRecorder.UNDECLARED_UPDATE,
            ).map { it to AppliedLimitType.DROP },
            rig.telemetry.appliedLimits,
        )
    }

    @Test
    fun `a duplicate declaration name is refused, and the data source refused this way changes nothing`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val first = rig.start("net", limit = 2)
        first.onStateChange("a", rig.clock.now())
        val second = rig.start("net", limit = 50, defaultValue = "second-initial")
        second.onStateChange("b", rig.clock.now())
        val seq = current().seq

        // the first data source's limit still stands, and its next change is the one that passes it
        first.onStateChange("c", rig.clock.now())

        assertEquals(1, rig.appliedLimitCount(StateRecorder.DECLARATION_REFUSED))
        assertEquals(2, rig.appliedLimitCount(StateRecorder.UNDECLARED_UPDATE))
        assertEquals(listOf("initial", "a"), journal.changes.map { it.value.text })
        assertEquals(seq + 1, current().seq)
        assertEquals("c", valueOf("net"))
        assertEquals(1, rig.appliedLimitCount(StateRecorder.stateLimitType("net")))
    }

    @Test
    fun `a declaration keeps seven attribute keys without the reserved ones and a change keeps only those`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val reserved = listOf("emb.app.state", "emb.state", "emb.app.state.extra", "emb.state.extra")
        val keys = (1..9).map { "k$it" }
        val a = rig.start("a", attributeKeys = reserved + keys)

        val attributes = LinkedHashMap<String, String>()
        (9 downTo 1).forEach { attributes["k$it"] = "v$it" }
        reserved.forEach { attributes[it] = "reserved" }
        attributes["other"] = "not declared"
        a.onStateChange("x", rig.clock.now(), attributes)

        val kept = journal.changes.last().attributes
        assertEquals((1..7).associate { "k$it" to "v$it" }, kept)
    }

    @Test
    fun `a negative limit acts as zero so every change is refused the first value included`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val a = rig.start("a", limit = -5)
        a.onStateChange("x", rig.clock.now())

        assertEquals(emptyList<StateJournalRecord.Change>(), journal.changes)
        val limit = journal.limits.single()
        assertEquals("a", limit.stateName)
        assertEquals(0, limit.limit)
        assertEquals(1L, limit.refusedSeq)
        assertEquals("x", valueOf("a"))
        assertEquals(2, rig.appliedLimitCount(StateRecorder.stateLimitType("a")))
    }

    @Test
    fun `changes made with no journal open take numbers and are counted for the next opening`() {
        val a = rig.start("a")
        val b = rig.start("b")
        a.onStateChange("x", rig.clock.now())
        a.onStateChange("y", rig.clock.now())
        assertEquals(4L, current().seq)
        assertEquals("y", valueOf("a"))

        val journal = FakeStateJournal()
        recorder.changeJournal(journal, 1234L)

        val opening = journal.opening
        assertEquals(listOf<StateJournalRecord>(opening), journal.records)
        assertEquals(1234L, opening.partStartTimeMs)
        assertEquals(4L, opening.snapshot.seq)
        assertEquals("y", opening.snapshot.valueOf("a")?.text)
        assertEquals("initial", opening.snapshot.valueOf("b")?.text)
        assertEquals(mapOf("a" to 3, "b" to 1), opening.notInSessionCounts)

        // a later opening no longer carries those counts
        val next = FakeStateJournal()
        recorder.changeJournal(next, 1300L)
        assertEquals(emptyMap<String, Int>(), next.opening.notInSessionCounts)
        assertEquals(4L, next.opening.snapshot.seq)
        b.onStateChange("z", rig.clock.now())
        assertEquals(listOf(5L), next.changes.map { it.seq })
    }

    @Test
    fun `a change with a journal open is handed over with its number time value and kept attributes`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val a = rig.start("a", attributeKeys = listOf("reason"))
        val b = rig.start("b")
        val at = rig.clock.now() - 10

        a.onStateChange("x", at, mapOf("reason" to "tap", "unlisted" to "dropped"))
        b.onStateChange("y", at + 1)

        val changes = journal.changes
        assertEquals(listOf(1L, 2L, 3L, 4L), changes.map { it.seq })
        assertEquals(listOf("a", "b", "a", "b"), changes.map { it.name })
        assertEquals(listOf("initial", "initial", "x", "y"), changes.map { it.value.text })
        assertEquals(listOf(at, at + 1), changes.drop(2).map { it.timeMs })
        assertEquals(mapOf("reason" to "tap"), changes[2].attributes)
        assertEquals(emptyMap<String, String>(), changes[3].attributes)
    }

    @Test
    fun `a state's own limit refuses further changes and records the first refusal once`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val b = rig.start("b")
        val a = rig.start("a", limit = 3)
        a.onStateChange("1", rig.clock.now())
        a.onStateChange("2", rig.clock.now())
        val refusedAt = rig.clock.now() - 5
        a.onStateChange("3", refusedAt)
        val refusedSeq = current().seq
        a.onStateChange("4", rig.clock.now())
        b.onStateChange("z", rig.clock.now())

        assertEquals(listOf("initial", "initial", "1", "2", "z"), journal.changes.map { it.value.text })
        assertEquals(7L, current().seq)
        assertEquals("4", valueOf("a"))

        val limit = journal.limits.single()
        assertEquals("a", limit.stateName)
        assertEquals(3, limit.limit)
        assertEquals(refusedSeq, limit.refusedSeq)
        assertEquals(refusedAt, limit.refusedTimeMs)
        assertEquals(5L, refusedSeq)

        // the record of the limit comes before the change of the other state that followed the refusal
        val order = journal.records.map { it::class.java.simpleName }
        assertEquals(listOf("Opening", "Change", "Change", "Change", "Change", "LimitReached", "Change"), order)
        assertEquals(2, rig.appliedLimitCount(StateRecorder.stateLimitType("a")))
    }

    @Test
    fun `the limit every state shares refuses changes of any state and is checked after a state's own`() {
        rig = StateRig(globalLimit = 4)
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val a = rig.start("a")
        val b = rig.start("b")
        a.onStateChange("1", rig.clock.now())
        b.onStateChange("1", rig.clock.now())
        assertEquals(4, journal.changes.size)

        val refusedAt = rig.clock.now() - 3
        a.onStateChange("2", refusedAt)
        val refusedSeq = current().seq
        b.onStateChange("2", rig.clock.now())
        rig.start("none", limit = 0)

        val limits = journal.limits
        assertEquals(2, limits.size)
        val shared = limits.first()
        assertNull(shared.stateName)
        assertEquals(4, shared.limit)
        assertEquals(refusedSeq, shared.refusedSeq)
        assertEquals(refusedAt, shared.refusedTimeMs)
        assertEquals(4, journal.changes.size)
        assertEquals(2, rig.appliedLimitCount(StateRecorder.GLOBAL_LIMIT_REACHED))

        // a state whose own limit refuses the change is counted under that limit rather than the shared one
        assertEquals("none", limits.last().stateName)
        assertEquals(1, rig.appliedLimitCount(StateRecorder.stateLimitType("none")))
        assertEquals(2, rig.appliedLimitCount(StateRecorder.GLOBAL_LIMIT_REACHED))
        assertEquals("initial", valueOf("none"))
    }

    @Test
    fun `closing records what was refused and dropped and only for states with something missing`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val a = rig.start("a", limit = 2)
        val b = rig.start("b")
        val c = rig.start("c")
        a.onStateChange("a1", rig.clock.now())
        a.onStateChange("a2", rig.clock.now())
        a.onStateChange("a3", rig.clock.now())
        val lastASeq = current().seq
        b.onStateChange("initial", rig.clock.now(), droppedTransitions = 5)
        c.onStateChange("c1", rig.clock.now())

        recorder.changeJournal(null, 0L)

        val close = checkNotNull(journal.close)
        assertEquals(journal.records.last(), close)
        assertEquals(current().seq, close.lastSeq)
        assertEquals(2, close.refusedChanges)
        assertNull(close.globalLimit)
        assertEquals(setOf("a", "b"), close.states.map { it.name }.toSet())

        val aEntry = close.states.single { it.name == "a" }
        assertEquals(2, aEntry.refused)
        assertEquals(0, aEntry.reportedDrops)
        assertEquals(2, aEntry.ownLimit)
        assertEquals("a3", aEntry.finalValue?.text)
        assertEquals(lastASeq, aEntry.lastSeqInPart)

        val bEntry = close.states.single { it.name == "b" }
        assertEquals(0, bEntry.refused)
        assertEquals(5, bEntry.reportedDrops)
        assertNull(bEntry.ownLimit)
        assertNull(bEntry.finalValue)
    }

    @Test
    fun `a close names the shared limit and both limits start again in the next part`() {
        rig = StateRig(globalLimit = 2)
        val first = FakeStateJournal()
        recorder.changeJournal(first, rig.clock.now())
        val a = rig.start("a")
        a.onStateChange("1", rig.clock.now())
        a.onStateChange("2", rig.clock.now())
        a.onStateChange("3", rig.clock.now())
        recorder.changeJournal(null, 0L)

        val firstClose = checkNotNull(first.close)
        assertEquals(2, firstClose.globalLimit)
        assertEquals(2, firstClose.refusedChanges)
        assertEquals(listOf("initial", "1"), first.changes.map { it.value.text })

        val second = FakeStateJournal()
        recorder.changeJournal(second, rig.clock.now())
        a.onStateChange("4", rig.clock.now())
        a.onStateChange("5", rig.clock.now())
        a.onStateChange("6", rig.clock.now())
        recorder.changeJournal(null, 0L)

        val secondClose = checkNotNull(second.close)
        assertEquals(listOf("4", "5"), second.changes.map { it.value.text })
        assertEquals(1, secondClose.refusedChanges)
        assertEquals(2, secondClose.globalLimit)
        assertEquals(1, secondClose.states.single().refused)
        assertNull(secondClose.states.single().ownLimit)
    }

    @Test
    fun `reported drops take no number and are carried to the close even when no journal was open`() {
        val b = rig.start("b")
        val seq = current().seq
        b.onStateChange("initial", rig.clock.now(), droppedTransitions = 3)
        assertEquals(seq, current().seq)

        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        b.onStateChange("initial", rig.clock.now(), droppedTransitions = 2)
        assertEquals(seq, current().seq)
        assertEquals(emptyList<StateJournalRecord.Change>(), journal.changes)
        recorder.changeJournal(null, 0L)

        val entry = checkNotNull(journal.close).states.single()
        assertEquals("b", entry.name)
        assertEquals(5, entry.reportedDrops)
        assertEquals(0, entry.refused)
    }

    @Test
    fun `changeJournal closes the current journal and opens the next atomically`() {
        val first = FakeStateJournal()
        val second = FakeStateJournal()
        val a = rig.start("a")
        recorder.changeJournal(first, 100L)
        a.onStateChange("x", rig.clock.now())

        recorder.changeJournal(second, 200L)

        val close = checkNotNull(first.close)
        assertEquals(2L, close.lastSeq)
        assertEquals(2L, second.opening.snapshot.seq)
        assertEquals(200L, second.opening.partStartTimeMs)
        assertEquals(emptyMap<String, Int>(), second.opening.notInSessionCounts)
        assertEquals(1, second.records.size)
    }

    @Test
    fun `a journal that has stopped is handed nothing more while changes still take numbers`() {
        val listener = FakeStateChangeListener()
        rig = StateRig(listener = listener)
        val journal = FakeStateJournal()
        val a = rig.start("a")
        recorder.changeJournal(journal, rig.clock.now())
        val handed = journal.records.size
        val told = listener.changed.size

        journal.progress.stopped = true
        a.onStateChange("x", rig.clock.now())
        a.onStateChange("y", rig.clock.now())
        recorder.changeJournal(null, 0L)

        assertEquals(3L, current().seq)
        assertEquals("y", valueOf("a"))
        assertEquals(handed, journal.records.size)
        assertEquals(told, listener.changed.size)
    }

    @Test
    fun `a listener is told of each opening and each listed change but not of refusals`() {
        val listener = FakeStateChangeListener()
        rig = StateRig(listener = listener)
        val b = rig.start("b")
        b.onStateChange("early", rig.clock.now())
        assertTrue(listener.opened.isEmpty())
        assertTrue(listener.changed.isEmpty())

        val journal = FakeStateJournal()
        recorder.changeJournal(journal, 500L)
        val opened = listener.opened.single()
        assertEquals(1, opened.ordinal)
        assertEquals(500L, opened.startTimeMs)
        assertEquals(2L, opened.snapshot.seq)
        assertEquals(journal.progress, opened.progress)

        val a = rig.start("a", limit = 2)
        a.onStateChange("x", rig.clock.now())
        a.onStateChange("refused", rig.clock.now())
        b.onStateChange("late", rig.clock.now())

        // the record of the limit is the fourth handed over, so the last change is the fifth
        assertEquals(listOf(2, 3, 5), listener.changed.map { it.ordinal })
        assertEquals(listOf("a", "a", "b"), listener.changed.map { it.change.name })
        assertEquals(listOf(3L, 4L, 6L), listener.changed.map { it.snapshot.seq })
        assertNull(listener.changed[0].previous)
        assertEquals("initial", listener.changed[1].previous?.text)
        assertEquals("early", listener.changed[2].previous?.text)
        assertEquals("late", listener.changed[2].snapshot.valueOf("b")?.text)
        assertTrue(listener.changed.all { it.progress === journal.progress })
    }

    @Test
    fun `a value generated by the SDK differs from the same text given by the app`() {
        val journal = FakeStateJournal()
        recorder.changeJournal(journal, rig.clock.now())
        val source = TestStateDataSource(rig.args)
        source.onDataCaptureEnabled()
        source.onStateChange(TestStateValue.SystemValue("same"), rig.clock.now())
        source.onStateChange(TestStateValue.NonSystemValue("same"), rig.clock.now())

        val values = journal.changes.map { it.value }
        assertEquals(listOf(false, true, false), values.map { it.generated })
        assertEquals("UNKNOWN", values.first().text)
        assertEquals(values.last(), current().valueOf("test"))
    }

    @Test
    fun `no number is lost or repeated while changes race with journals opening and closing`() {
        val globalLimit = Int.MAX_VALUE
        rig = StateRig(globalLimit = globalLimit)
        val threads = 4
        val changesPerThread = 2_000
        val sources = (0 until threads).map { rig.create("t$it", limit = Int.MAX_VALUE) }
        val journals = mutableListOf<FakeStateJournal>()
        val start = CountDownLatch(1)
        val writersDone = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)

        val writers = sources.map { source ->
            thread {
                try {
                    start.await()
                    source.onDataCaptureEnabled()
                    repeat(changesPerThread) { source.onStateChange("v$it", rig.clock.now()) }
                } catch (exc: Throwable) {
                    failure.set(exc)
                }
            }
        }
        val switcher = thread {
            try {
                start.await()
                var round = 0
                while (!writersDone.get() || round < SWITCHES) {
                    Thread.yield()
                    if (round % 2 == 0) {
                        val next = FakeStateJournal()
                        journals.add(next)
                        recorder.changeJournal(next, round.toLong())
                    } else {
                        recorder.changeJournal(null, 0L)
                    }
                    round++
                }
            } catch (exc: Throwable) {
                failure.set(exc)
            }
        }
        start.countDown()
        writers.forEach(Thread::join)
        writersDone.set(true)
        switcher.join()
        assertNull(failure.get())

        // whatever is left over is carried into one last journal, which is closed too
        val last = FakeStateJournal()
        journals.add(last)
        recorder.changeJournal(last, 0L)
        recorder.changeJournal(null, 0L)

        val total = (changesPerThread + 1L) * threads
        assertEquals(total, current().seq)
        var previousLastSeq = 0L
        var notInSession = 0L
        var listed = 0L
        for (journal in journals) {
            val opening = journal.opening
            val close = checkNotNull(journal.close)
            val missed = opening.notInSessionCounts.values.sumOf { it.toLong() }
            assertEquals(previousLastSeq + missed, opening.snapshot.seq)

            // every number between the opening and the close is listed here, once and in order
            val seqs = journal.changes.map { it.seq }
            assertEquals((opening.snapshot.seq + 1..close.lastSeq).toList(), seqs)
            assertEquals(0, close.refusedChanges)
            previousLastSeq = close.lastSeq
            notInSession += missed
            listed += seqs.size
        }
        assertEquals(total, previousLastSeq)
        assertEquals(total, notInSession + listed)
        assertEquals(emptyList<Any>(), rig.errorHandler.sdkErrorMessages)
    }

    @Test
    fun `readers never see one state ahead of another that was set before it`() {
        val a = rig.start("a", defaultValue = "0")
        val b = rig.start("b", defaultValue = "0")
        val updates = 20_000
        val done = AtomicBoolean(false)
        val violations = AtomicInteger()
        val reads = AtomicInteger()

        val readers = (0 until 2).map {
            thread {
                while (!done.get()) {
                    val snapshot = current()
                    val first = checkNotNull(snapshot.valueOf("a")).text.toInt()
                    val second = checkNotNull(snapshot.valueOf("b")).text.toInt()
                    reads.incrementAndGet()
                    if (second > first || first - second > 1) {
                        violations.incrementAndGet()
                    }
                }
            }
        }
        for (n in 1..updates) {
            a.onStateChange(n.toString(), rig.clock.now())
            b.onStateChange(n.toString(), rig.clock.now())
        }
        done.set(true)
        readers.forEach(Thread::join)

        assertEquals(0, violations.get())
        assertTrue(reads.get() > 0)
        assertEquals(updates.toString(), valueOf("a"))
        assertEquals(updates.toString(), valueOf("b"))
    }

    private companion object {
        const val SWITCHES = 600
    }
}
