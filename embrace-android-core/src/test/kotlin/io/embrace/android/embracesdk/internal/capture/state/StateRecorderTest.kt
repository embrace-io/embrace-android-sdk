package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateReplaySink
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class StateRecorderTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var recorder: StateRecorder
    private val network = StateDeclaration("network", 100)
    private val power = StateDeclaration("power", 100)
    private val screen =
        StateDeclaration("screen-automatic", 1000, listOf("smoothness.dropped_frames", "smoothness.expected_frames"))

    @Before
    fun setUp() {
        clock = FakeClock(START_MS)
        telemetry = FakeInternalTelemetryService()
        recorder = StateRecorder(clock, telemetry)
        listOf(network, power, screen).forEach(recorder::onDeclaration)
    }

    @Test
    fun `changes of every state share one run of numbers and a repeated value takes none`() {
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        report(network, "wifi")
        report(screen, "Initializing", generated = true)
        report(network, "wifi", dropped = 2)
        report(power, "normal")
        report(network, "none")

        assertEquals(listOf(1L, 2L, 3L, 4L), sink.changes().map { it.sequence })
        assertEquals(listOf("network", "screen-automatic", "power", "network"), sink.changes().map { it.name })
        assertEquals(4L, recorder.current().sequence)
        assertEquals("network=none;screen-automatic~Initializing;power=normal", recorder.current().packed)
        assertEquals(emptyList<String>(), counted())

        // the same text given by the app is another value than the one the SDK made up
        report(screen, "Initializing", generated = false)
        assertEquals(5L, recorder.current().sequence)
        assertFalse(recorder.current().valueOf("screen-automatic")!!.generated)
    }

    @Test
    fun `a repeat that reaches the recorder with no dropped changes is counted and not recorded`() {
        report(network, "wifi")
        report(network, "wifi")
        assertEquals(1L, recorder.current().sequence)
        assertEquals(listOf("state_repeat"), counted())
    }

    @Test
    fun `updates from a declaration other than the accepted one are ignored`() {
        val impostor = StateDeclaration("network", 100)
        val unknown = StateDeclaration("battery", 100)
        recorder.onUpdate(StateUpdate(impostor, "wifi", false, clock.now()))
        recorder.onUpdate(StateUpdate(unknown, "full", false, clock.now()))

        assertTrue(recorder.current().isEmpty())
        assertEquals(0L, recorder.current().sequence)
        assertEquals(listOf(StateCounts.UNDECLARED_UPDATE, StateCounts.UNDECLARED_UPDATE), counted())
    }

    @Test
    fun `declaring a name twice or declaring a malformed name is refused`() {
        val second = StateDeclaration("network", 5)
        val malformed = StateDeclaration("Net.Work", 100)
        recorder.onDeclaration(second)
        recorder.onDeclaration(malformed)
        assertEquals(listOf("state_declaration", "state_declaration"), counted())

        // the first declaration's limit still applies, and neither refused declaration can report
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        recorder.onUpdate(StateUpdate(second, "wifi", false, clock.now()))
        recorder.onUpdate(StateUpdate(malformed, "wifi", false, clock.now()))
        repeat(6) { report(network, "v$it") }
        assertEquals(6, sink.changes().size)
    }

    @Test
    fun `a declaration keeps seven usable attribute keys and a change keeps only those`() {
        val keys = listOf("emb.app.state.new_value", "emb.state.x", "emb.app.state", "emb.state", "k1", "k1") +
            (2..9).map { "k$it" } + "k".repeat(1500)
        val busy = StateDeclaration("busy", -3, keys)
        recorder.onDeclaration(busy)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)

        // a limit below zero lists nothing
        recorder.onUpdate(StateUpdate(busy, "a", false, clock.now()))
        assertEquals(0, sink.changes().size)

        val roomy = StateDeclaration("roomy", 10, keys)
        recorder.onDeclaration(roomy)
        val offered = (keys + "undeclared").associateWith { "value-of-$it" } + ("k2" to "v".repeat(2500))
        recorder.onUpdate(StateUpdate(roomy, "a", false, clock.now(), offered))
        val kept = sink.changes().single().attributes
        assertEquals(listOf("k1", "k2", "k3", "k4", "k5", "k6", "k7"), kept.keys.toList())
        assertEquals("v".repeat(1997) + "...", kept["k2"])

        // attributes sent along with a count of dropped changes are not kept
        recorder.onUpdate(StateUpdate(roomy, "b", false, clock.now(), mapOf("k1" to "x"), droppedChanges = 1))
        assertTrue(sink.changes().last().attributes.isEmpty())
    }

    @Test
    fun `an attribute key longer than the limit is written cut`() {
        val longKey = "k".repeat(1500)
        val state = StateDeclaration("long-key", 10, listOf(longKey))
        recorder.onDeclaration(state)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        recorder.onUpdate(StateUpdate(state, "a", false, clock.now(), mapOf(longKey to "x")))
        assertEquals(listOf("k".repeat(997) + "..."), sink.changes().single().attributes.keys.toList())
    }

    @Test
    fun `changes made with no journal open are numbered and counted for the next journal alone`() {
        report(network, "unknown")
        report(screen, "Initializing", generated = true)
        report(network, "wifi")

        val first = RecordingSink()
        recorder.openJournal(first, START_MS + 5)
        val opening = first.opening()
        assertEquals(3L, opening.sequence)
        assertEquals(START_MS + 5, opening.startTimeMs)
        assertEquals(
            listOf("network=wifi", "screen-automatic~Initializing"),
            opening.values.map { "${it.name}${it.value.packedSeparator()}${it.value.text}" },
        )
        assertEquals(
            mapOf("network" to 2, "screen-automatic" to 1),
            opening.notInSessionCounts.associate {
                it.name to it.count
            },
        )
        assertTrue(first.changes().isEmpty())

        report(network, "none")
        recorder.closeJournal()
        assertEquals(4L, first.close().lastSequence)
        assertEquals(0, first.close().refusedChanges)
        assertTrue(first.close().states.isEmpty())
        assertNull(first.close().globalLimit)

        report(power, "low")
        report(power, "normal")
        val second = RecordingSink()
        recorder.openJournal(second, START_MS + 10)
        assertEquals(6L, second.opening().sequence)
        assertEquals(mapOf("power" to 2), second.opening().notInSessionCounts.associate { it.name to it.count })

        // the count went to that journal and is not given again
        recorder.closeJournal()
        val third = RecordingSink()
        recorder.openJournal(third, START_MS + 20)
        assertTrue(third.opening().notInSessionCounts.isEmpty())
        assertEquals(6L, third.opening().sequence)
    }

    @Test
    fun `opening a journal while another is open ends the first in the same step`() {
        val first = RecordingSink()
        val second = RecordingSink()
        recorder.openJournal(first, START_MS)
        report(network, "wifi")
        recorder.openJournal(second, START_MS + 1)
        report(network, "none")

        assertEquals(listOf(1L), first.changes().map { it.sequence })
        assertEquals(1L, first.close().lastSequence)
        assertEquals(1L, second.opening().sequence)
        assertTrue(second.opening().notInSessionCounts.isEmpty())
        assertEquals(listOf(2L), second.changes().map { it.sequence })
    }

    @Test
    fun `past a state's own limit the value keeps following and the losses are counted when the part ends`() {
        val small = StateDeclaration("small", 3)
        recorder.onDeclaration(small)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        report(network, "wifi")
        repeat(5) { report(small, "v$it") }
        report(network, "none")
        report(small, "final", generated = true)

        assertEquals(listOf(1L, 2L, 3L, 4L, 7L), sink.changes().map { it.sequence })
        assertEquals("final", recorder.current().valueOf("small")?.text)
        val limit = sink.limits().single()
        assertEquals("small", limit.name)
        assertEquals(3, limit.limit)
        assertEquals(5L, limit.sequence)
        // the marker is queued before any change listed after the one it refused
        val limitAt = sink.records.indexOfFirst { it.second === limit }
        val nextListedAt = sink.records.indexOfFirst { (it.second as? StateJournalRecord.Change)?.sequence == 7L }
        assertTrue(limitAt < nextListedAt)
        assertEquals(List(3) { StateCounts.STATE_LIMIT }, counted())

        recorder.closeJournal()
        val close = sink.close()
        assertEquals(8L, close.lastSequence)
        assertEquals(3, close.refusedChanges)
        assertNull(close.globalLimit)
        val tally = close.states.single()
        assertEquals("small", tally.name)
        assertEquals(3, tally.refusedChanges)
        assertEquals(0, tally.reportedDrops)
        assertEquals(3, tally.limit)
        assertEquals(StateValue("final", true), tally.finalValue)
        assertEquals(8L, tally.finalSequence)

        // the count starts again with the next journal
        val next = RecordingSink()
        recorder.openJournal(next, START_MS + 1)
        report(small, "again")
        assertEquals(1, next.changes().size)
        assertTrue(next.limits().isEmpty())
    }

    @Test
    fun `the limit shared by all states counts listed changes only and is marked once`() {
        recorder = StateRecorder(clock, telemetry, maxChangesInJournal = 4)
        val small = StateDeclaration("small", 2)
        listOf(network, small).forEach(recorder::onDeclaration)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        repeat(3) { report(small, "s$it") } // two listed, one refused by its own limit
        repeat(4) { report(network, "n$it") } // two listed, two refused by the shared limit

        assertEquals(listOf(1L, 2L, 4L, 5L), sink.changes().map { it.sequence })
        assertEquals(listOf("small" to 3L, null to 6L), sink.limits().map { it.name to it.sequence })
        assertEquals(4, sink.limits().last().limit)
        assertEquals(
            listOf(StateCounts.STATE_LIMIT, StateCounts.GLOBAL_LIMIT, StateCounts.GLOBAL_LIMIT),
            counted(),
        )

        recorder.closeJournal()
        val close = sink.close()
        assertEquals(3, close.refusedChanges)
        assertEquals(4, close.globalLimit)
        val tallies = close.states.associateBy { it.name }
        assertEquals(2, tallies.getValue("network").refusedChanges)
        assertNull(tallies.getValue("network").limit)
        assertEquals(StateValue("n3"), tallies.getValue("network").finalValue)
        assertEquals(7L, tallies.getValue("network").finalSequence)
        assertEquals(2, tallies.getValue("small").limit)
        assertEquals(3L, tallies.getValue("small").finalSequence)
    }

    @Test
    fun `dropped changes reported by an instrumentation are counted apart and take no number`() {
        report(network, "wifi", dropped = 4) // reported while no journal is open
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        report(network, "wifi", dropped = 3) // a repeat that only carries a count
        report(network, "none", dropped = 2)
        assertEquals(2L, recorder.current().sequence)
        assertEquals(mapOf("network" to 1), sink.opening().notInSessionCounts.associate { it.name to it.count })

        recorder.closeJournal()
        val tally = sink.close().states.single()
        assertEquals(0, sink.close().refusedChanges)
        assertEquals(0, tally.refusedChanges)
        assertEquals(9, tally.reportedDrops)
        assertNull(tally.finalValue)
        assertNull(tally.finalSequence)
        assertNull(tally.limit)
        assertTrue(counted().isEmpty())
    }

    @Test
    fun `counts stop at the largest value they can hold`() {
        report(network, "wifi", dropped = Int.MAX_VALUE)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        report(network, "none", dropped = 10)
        recorder.closeJournal()
        assertEquals(Int.MAX_VALUE, sink.close().states.single().reportedDrops)
    }

    @Test
    fun `a time is answered from the snapshots kept and never from the nearest one`() {
        assertSame(StateSnapshot.EMPTY, recorder.at(0))

        clock.setCurrentTime(START_MS + 10)
        report(network, "a")
        report(network, "b") // recorded in the same millisecond
        clock.setCurrentTime(START_MS + 20)
        report(network, "c")

        // before the first change nothing had a value, and that is known while the empty snapshot is still kept
        assertEquals(0L, recorder.at(START_MS + 9)?.sequence)
        // a time equal to the moment of a change is after it, and the last change of that millisecond wins
        assertEquals(2L, recorder.at(START_MS + 10)?.sequence)
        assertEquals(2L, recorder.at(START_MS + 19)?.sequence)
        assertEquals(3L, recorder.at(START_MS + 20)?.sequence)
        assertEquals(3L, recorder.at(START_MS + 5000)?.sequence)

        repeat(61) {
            clock.tick(10)
            report(network, "v$it")
        }
        // 64 changes have been made: the empty snapshot has gone, so a time before the oldest kept is not known
        assertEquals(64L, recorder.current().sequence)
        assertNull(recorder.at(START_MS + 9))
        assertEquals(2L, recorder.at(START_MS + 10)?.sequence)

        repeat(2) {
            clock.tick(10)
            report(network, "late$it")
        }
        // the two changes of the first millisecond have now gone as well
        assertNull(recorder.at(START_MS + 10))
        assertNull(recorder.at(START_MS + 19))
        assertEquals(3L, recorder.at(START_MS + 20)?.sequence)
        assertEquals(66L, recorder.at(clock.now())?.sequence)
    }

    @Test
    fun `reports racing on several threads each get their own number and no snapshot mixes moments`() {
        val threads = 4
        val perThread = 2000
        val states = (0 until threads).map { StateDeclaration("state-$it", perThread) }
        states.forEach(recorder::onDeclaration)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads + 1)
        val torn = AtomicInteger()
        val reading = AtomicBoolean(true)
        val reader = pool.submit {
            start.await()
            while (reading.get()) {
                // each state reports its own counter, so in any one snapshot the values must add up to its number
                val seen = recorder.current()
                var total = 0L
                for (i in 0 until seen.size) {
                    total += seen.valueAt(i).text.toLong()
                }
                if (total != seen.sequence) {
                    torn.incrementAndGet()
                }
            }
        }
        val writers = states.map { state ->
            pool.submit {
                start.await()
                for (i in 1..perThread) {
                    recorder.onUpdate(StateUpdate(state, i.toString(), false, clock.now()))
                }
            }
        }
        start.countDown()
        writers.forEach { it.get(30, TimeUnit.SECONDS) }
        reading.set(false)
        reader.get(30, TimeUnit.SECONDS)
        pool.shutdown()

        val numbers = sink.changes().map { it.sequence }
        assertEquals((1L..(threads * perThread).toLong()).toList(), numbers)
        assertEquals(0, torn.get())
        // within one state the values were handed over in the order they were reported
        states.forEach { state ->
            assertEquals((1..perThread).map(Int::toString), sink.changes().filter { it.name == state.name }.map { it.value.text })
        }
    }

    @Test
    fun `a journal whose queue refuses an entry is stopped and nothing escapes to the reporter`() {
        listOf<Throwable>(RejectedExecutionException("shut down"), IllegalStateException("boom")).forEach { failure ->
            telemetry.appliedLimits.clear()
            val sink = RecordingSink()
            recorder.openJournal(sink, START_MS)
            report(network, "first-${failure.javaClass.simpleName}")
            sink.failure = failure
            report(network, "second-${failure.javaClass.simpleName}")
            report(network, "third-${failure.javaClass.simpleName}")

            assertTrue(sink.progress.stopped)
            assertEquals(1, sink.changes().size)
            assertEquals("third-${failure.javaClass.simpleName}", recorder.current().valueOf("network")?.text)
            assertEquals(listOf(StateCounts.JOURNAL_STOPPED), counted())

            // a stopped journal gets no last entry, and what was made after the stop is in no later count
            sink.failure = null
            recorder.closeJournal()
            assertEquals(2, sink.records.size)
            val next = RecordingSink()
            recorder.openJournal(next, START_MS)
            assertTrue(next.opening().notInSessionCounts.isEmpty())
            recorder.closeJournal()
        }
    }

    @Test
    fun `a journal that cannot take its first entry is stopped`() {
        val sink = RecordingSink().apply { failure = RejectedExecutionException() }
        recorder.openJournal(sink, START_MS)
        assertTrue(sink.progress.stopped)
        assertEquals(listOf(StateCounts.JOURNAL_STOPPED), counted())
    }

    @Test
    fun `what a journal lists is relayed with the value before and nothing else is`() {
        val replay = RecordingReplay()
        recorder.replaySink = replay
        val small = StateDeclaration("small", 1)
        recorder.onDeclaration(small)
        report(network, "unknown") // no journal open

        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS + 3)
        report(network, "wifi")
        report(small, "one")
        report(small, "two") // refused by the limit
        recorder.closeJournal()
        report(network, "none") // no journal open

        assertEquals(listOf("open:0:${START_MS + 3}:1", "change:1:network:unknown->wifi:2", "change:2:small:null->one:3"), replay.calls)
        assertSame(sink.progress, replay.progresses.distinct().single())
    }

    @Test
    fun `a relay that throws does not affect what is recorded`() {
        recorder.replaySink = object : StateReplaySink {
            override fun onJournalOpened(
                progress: StateJournalProgress,
                ordinal: Int,
                startTimeMs: Long,
                snapshot: StateSnapshot,
            ) =
                error("open")

            override fun onChangeListed(
                progress: StateJournalProgress,
                ordinal: Int,
                change: StateJournalRecord.Change,
                snapshot: StateSnapshot,
                previous: StateValue?,
            ) = error("change")
        }
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)
        report(network, "wifi")
        assertEquals(1, sink.changes().size)
        assertFalse(sink.progress.stopped)
    }

    @Test
    fun `over-long attribute keys that share their first thousand characters take a single place among a state's keys`() {
        val first = "k".repeat(1100) + "-first"
        val second = "k".repeat(1100) + "-second"
        val cut = "k".repeat(997) + "..."

        // the second spelling is a repeat of the first, so it takes none of the seven places and the sixth short key still fits
        val state = StateDeclaration("cut-keys", 10, listOf(first, second) + (1..7).map { "k$it" })
        recorder.onDeclaration(state)
        val sink = RecordingSink()
        recorder.openJournal(sink, START_MS)

        // on a change too: of two keys that cut to the same text the one that comes first is kept
        val offered = linkedMapOf(second to "from-second", first to "from-first", "k6" to "six", "k7" to "seven")
        recorder.onUpdate(StateUpdate(state, "a", false, clock.now(), offered))
        assertEquals(mapOf(cut to "from-second", "k6" to "six"), sink.changes().last().attributes)

        // and a key given already cut is the same key
        recorder.onUpdate(StateUpdate(state, "b", false, clock.now(), mapOf(cut to "as-written")))
        assertEquals(mapOf(cut to "as-written"), sink.changes().last().attributes)
    }

    private fun report(declaration: StateDeclaration, value: String, generated: Boolean = false, dropped: Int = 0) {
        recorder.onUpdate(StateUpdate(declaration, value, generated, clock.now(), droppedChanges = dropped))
    }

    private fun counted(): List<String> = telemetry.appliedLimits.map { it.first }

    private fun StateValue.packedSeparator(): String = if (generated) "~" else "="

    private class RecordingSink : StateJournalSink {
        override val progress = StateJournalProgress()
        val records = ArrayList<Pair<Int, StateJournalRecord>>()
        var failure: Throwable? = null

        @Synchronized
        override fun append(ordinal: Int, record: StateJournalRecord) {
            failure?.let { throw it }
            assertEquals(records.size, ordinal)
            records.add(ordinal to record)
        }

        fun opening() = records.first().second as StateJournalRecord.Opening
        fun changes() = records.mapNotNull { it.second as? StateJournalRecord.Change }
        fun limits() = records.mapNotNull { it.second as? StateJournalRecord.LimitReached }
        fun close() = records.last().second as StateJournalRecord.Close
    }

    private class RecordingReplay : StateReplaySink {
        val calls = ArrayList<String>()
        val progresses = ArrayList<StateJournalProgress>()

        override fun onJournalOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot) {
            progresses.add(progress)
            calls.add("open:$ordinal:$startTimeMs:${snapshot.sequence}")
        }

        override fun onChangeListed(
            progress: StateJournalProgress,
            ordinal: Int,
            change: StateJournalRecord.Change,
            snapshot: StateSnapshot,
            previous: StateValue?,
        ) {
            progresses.add(progress)
            calls.add("change:$ordinal:${change.name}:${previous?.text}->${change.value.text}:${snapshot.sequence}")
        }
    }

    private companion object {
        const val START_MS = 1_000_000L
    }
}
