package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalSettlement
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.declaration.StateDeclaration
import io.embrace.android.embracesdk.internal.state.declaration.StateUpdate
import io.embrace.android.embracesdk.internal.state.replay.StateEvent
import io.embrace.android.embracesdk.internal.state.replay.StateEventQueue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class StateRecorderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var journals: JournalFixture
    private lateinit var recorder: StateRecorder
    private lateinit var network: StateDeclaration
    private lateinit var screen: StateDeclaration

    @Before
    fun setUp() {
        clock = FakeClock()
        telemetry = FakeInternalTelemetryService()
        journals = JournalFixture(tempFolder.newFolder("sessions"))
        recorder = StateRecorder(clock, telemetry, { "process-a" }, null)
        network = StateDeclaration("network", 100, emptyList(), null)
        screen = StateDeclaration("screen-automatic", 1000, listOf("smoothness.dropped_frames", "smoothness.expected_frames"), null)
        recorder.declare(network)
        recorder.declare(screen)
    }

    @Test
    fun `sequence starts at 1 across states and repeats do not advance it`() {
        report(network, "unknown")
        report(screen, "Initializing", generated = true)
        report(network, "unknown")
        report(network, "wifi")
        val snapshot = recorder.current()
        assertEquals(3L, snapshot.seq)
        assertEquals("network=wifi;screen-automatic~Initializing", snapshot.packed())
        assertEquals(listOf("state_repeat"), counts())
    }

    @Test
    fun `a generated value and an app's value of the same text are two values`() {
        report(screen, "Initializing", generated = true)
        report(screen, "Initializing")
        assertEquals(2L, recorder.current().seq)
    }

    @Test
    fun `repeat with drops adds to the dropped count without advancing seq`() {
        val (journal, file) = journals.newJournal()
        report(network, "wifi")
        recorder.changePart(journal, 1_000)
        report(network, "wifi", dropped = 3)
        recorder.changePart(null, 0)
        val close = journals.readable(file).close
        assertEquals(1L, close?.lastSeq)
        assertEquals(3, close?.states?.single()?.dropped)
        assertNull(close?.states?.single()?.finalValue)
        assertTrue(counts().isEmpty())
    }

    @Test
    fun `updates for unknown names or foreign declarations are dropped and counted`() {
        report(StateDeclaration("thermal", 100, emptyList(), null), "light")
        report(StateDeclaration("network", 100, emptyList(), null), "wifi")
        assertTrue(recorder.current().isEmpty)
        assertEquals(listOf("state_undeclared_update", "state_undeclared_update"), counts())
    }

    @Test
    fun `invalid or duplicate declaration names are rejected and counted`() {
        recorder.declare(StateDeclaration("Thermal", 100, emptyList(), null))
        recorder.declare(StateDeclaration("network", 5, emptyList(), null))
        assertEquals(listOf("state_declaration", "state_declaration"), counts())
    }

    @Test
    fun `undeclared change attributes are removed and truncated duplicate keys keep the first`() {
        val longKey = "k".repeat(997)
        val custom = StateDeclaration(
            name = "custom",
            changeLimit = 100,
            attributeKeys = listOf(" ", "emb.app.state.x", "emb.state", longKey + "aaaa", longKey + "bbbb") +
                listOf("a", "b", "c", "d", "e", "f", "g"),
            hostedReceiver = null,
        )
        recorder.declare(custom)
        val (journal, file) = journals.newJournal()
        recorder.changePart(journal, 1_000)
        report(
            custom,
            "v",
            attributes = linkedMapOf(longKey + "bbbb" to "first", longKey + "aaaa" to "second", "a" to "1", "g" to "7", "z" to "26"),
        )
        val change = journals.readable(file).changes.single()
        assertEquals(mapOf("$longKey..." to "first", "a" to "1"), change.attributes)
    }

    @Test
    fun `over-limit changes consume sequence numbers and update the value, with one limit record`() {
        val tiny = StateDeclaration("tiny", 2, emptyList(), null)
        recorder.declare(tiny)
        val (journal, file) = journals.newJournal()
        recorder.changePart(journal, 1_000)
        (1..5).forEach { report(tiny, "v$it") }
        report(network, "wifi")
        recorder.changePart(null, 0)

        assertEquals(StateValue("v5", false), recorder.current().valueOf("tiny"))
        val read = journals.readable(file)
        assertEquals(listOf(1L, 2L, 6L), read.changes.map { it.seq })
        assertEquals(listOf("tiny" to 3L), read.limits.map { it.name to it.refusedSeq })
        val tinyClose = read.close?.states?.single { it.name == "tiny" }
        assertEquals(3, tinyClose?.refused)
        assertEquals(2, tinyClose?.ownLimit)
        assertEquals(StateValue("v5", false), tinyClose?.finalValue)
        assertEquals(5L, tinyClose?.finalSeq)
        assertEquals(3, read.close?.refusedTotal)
        assertEquals(List(3) { "state_change_limit" }, counts())
    }

    @Test
    fun `the global limit counts listed changes alone and is recorded once`() {
        val big = StateDeclaration("big", 20_000, emptyList(), null)
        recorder.declare(big)
        val (journal, file) = journals.newJournal()
        recorder.changePart(journal, 1_000)
        repeat(StateLimits.GLOBAL_CHANGE_LIMIT + 2) { report(big, "v$it") }
        recorder.changePart(null, 0)

        val read = journals.readable(file)
        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT, read.changes.size)
        assertEquals(listOf<String?>(null), read.limits.map { it.name })
        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT, read.close?.globalLimit)
        assertEquals(2, read.close?.refusedTotal)
        assertNull(read.close?.states?.single()?.ownLimit)
        assertEquals(List(2) { "state_global_change_limit" }, counts())
    }

    @Test
    fun `changes with no open journal are tallied and reported in the next opening`() {
        val (first, firstFile) = journals.newJournal()
        report(network, "unknown")
        recorder.changePart(first, 1_000)
        report(network, "wifi")
        recorder.changePart(null, 0)
        report(network, "none")
        report(network, "wifi")
        report(screen, "Home")
        val (second, secondFile) = journals.newJournal()
        recorder.changePart(second, 2_000)

        val opening = journals.readable(secondFile).opening
        assertEquals(5L, opening.seq)
        assertEquals(listOf("network" to "wifi", "screen-automatic" to "Home"), opening.values.map { it.name to it.value.text })
        assertEquals(listOf("network" to 2, "screen-automatic" to 1), opening.notInSessionCounts.map { it.name to it.count })
        // journals chain: this one opens where the last closed plus the changes made between them
        val closed = journals.readable(firstFile).close?.lastSeq ?: 0
        assertEquals(opening.seq, closed + opening.notInSessionCounts.sumOf { it.count })
    }

    @Test
    fun `opening before any value is recorded has sequence 0 and is empty`() {
        val (journal, file) = journals.newJournal()
        recorder.changePart(journal, 1_000)
        report(network, "unknown")
        val read = journals.readable(file)
        assertEquals(0L, read.opening.seq)
        assertTrue(read.opening.values.isEmpty())
        assertEquals(listOf(1L), read.changes.map { it.seq })
    }

    @Test
    fun `parallel updates receive distinct sequence numbers`() {
        val (journal, file) = journals.newJournal()
        recorder.changePart(journal, 1_000)
        val threads = 8
        val perThread = 200
        val states = (0 until threads).map { StateDeclaration("state-$it", 1000, emptyList(), null).also(recorder::declare) }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        states.forEach { state ->
            pool.execute {
                start.await()
                repeat(perThread) { report(state, "v$it") }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        recorder.changePart(null, 0)

        val read = journals.readable(file)
        assertEquals((1L..threads * perThread).toList(), read.changes.map { it.seq })
        // within each state the values arrive in the order its thread reported them
        states.forEach { state ->
            assertEquals((0 until perThread).map { "v$it" }, read.changes.filter { it.name == state.name }.map { it.value.text })
        }
    }

    @Test
    fun `clock failure aborts the update and its seq is reused by the next change`() {
        var throwing = false
        val throwingClock = Clock { 1L.also { check(!throwing) { "clock" } } }
        val local = StateRecorder(throwingClock, telemetry, { "process-a" }, null).apply { declare(network) }
        local.update(update(network, "unknown"))
        throwing = true
        assertThrows(IllegalStateException::class.java) { local.update(update(network, "wifi", dropped = 2)) }
        throwing = false
        local.update(update(network, "none"))
        assertEquals(2L, local.current().seq)
        assertEquals(StateValue("none", false), local.current().valueOf("network"))
    }

    @Test
    fun `replay failure on a change keeps the journal record and counts the lost event`() {
        val throwing = object : StateEventQueue {
            override fun changeEvent(
                change: JournalRecord.Change,
                snapshot: StateSnapshot,
                previous: StateValue?,
            ): StateEvent =
                StateEvent.Change(change.seq, change.timestampMs, snapshot, {}, change.name, change.value, previous, change.attributes)

            override fun snapshotEvent(seq: Long, partStartMs: Long, snapshot: StateSnapshot): StateEvent =
                StateEvent.Snapshot(seq, partStartMs, snapshot) {}

            override fun tell(event: StateEvent): Boolean = error("replay")
        }
        val local = StateRecorder(clock, telemetry, { "process-a" }, throwing).apply { declare(network) }
        val (journal, file) = journals.newJournal()
        local.changePart(journal, 1_000)
        assertThrows(IllegalStateException::class.java) { local.update(update(network, "wifi")) }
        assertThrows(IllegalStateException::class.java) { local.update(update(network, "none")) }
        assertFalse(journal.stopped)
        assertEquals(listOf(1L, 2L), journals.readable(file).changes.map { it.seq })
        assertEquals(List(2) { "state_change_event" }, counts())
    }

    @Test
    fun `a record that cannot be handed to the SDK's own shut down worker stops the journal and the reporter sees nothing`() {
        val pool = WorkerThreadPoolImpl(journals.errorHandler)
        val worker = pool.backgroundWorker(Worker.Background.SessionPersistenceWorker)
        val (journal, _) = journals.newJournal(worker)
        recorder.changePart(journal, 1_000)
        pool.close()
        // the opening's append was already due, so it still runs: wait for it before handing over more
        assertTrue(pool.awaitTermination(5_000))
        report(network, "wifi")
        report(network, "none")
        assertTrue(journal.stopped)
        assertEquals(1, journals.stops)
        assertEquals(StateValue("none", false), recorder.current().valueOf("network"))
    }

    @Test
    fun `a record that cannot be handed to a worker that throws stops the journal and the reporter sees nothing`() {
        val executor = BlockingScheduledExecutorService(blockingMode = false)
        val (journal, _) = journals.newJournal(BackgroundWorker(executor))
        recorder.changePart(journal, 1_000)
        executor.shutdown()
        report(network, "wifi")
        assertTrue(journal.stopped)
        assertEquals(1, journals.stops)
        assertEquals(1L, recorder.current().seq)
    }

    @Test
    fun `updates after a journal halt still advance seq and value but skip the tallies`() {
        val journal = FakeJournal(stopped = true)
        recorder.changePart(journal, 1_000)
        report(network, "wifi")
        assertEquals(1L, recorder.current().seq)
        assertTrue(journal.offered.filterIsInstance<JournalRecord.Change>().isEmpty())
        assertTrue(counts().isEmpty())
    }

    @Test
    fun `failure before the previous close is queued stops both journals`() {
        var throwing = false
        val processIdentifier = { "process-a".also { check(!throwing) { "pid" } } }
        val local = StateRecorder(clock, telemetry, processIdentifier, null)
        local.declare(network)
        val (first, firstFile) = journals.newJournal()
        val (second, secondFile) = journals.newJournal()
        local.changePart(first, 1_000)
        local.update(update(network, "wifi"))
        throwing = true
        assertThrows(IllegalStateException::class.java) { local.changePart(second, 2_000) }
        local.update(update(network, "none"))

        assertNull(journals.readable(firstFile).close)
        assertTrue(second.stopped)
        assertEquals(2, journals.stops)
        assertEquals(
            io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Absent,
            journals.read(secondFile),
        )
    }

    @Test
    fun `a throw as the starting part's snapshot event is made leaves the ended part closed and stops the starting one`() {
        val local =
            StateRecorder(clock, telemetry, { "process-a" }, throwingQueue(onSnapshot = true, onTellSnapshot = false))
        local.declare(network)
        val (first, firstFile) = journals.newJournal()
        val (second, secondFile) = journals.newJournal()
        local.changePart(first, 1_000)
        local.update(update(network, "wifi"))
        assertThrows(IllegalStateException::class.java) { local.changePart(second, 2_000) }

        assertEquals(1L, journals.readable(firstFile).close?.lastSeq)
        assertTrue(second.stopped)
        assertEquals(
            io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Absent,
            journals.read(secondFile),
        )
    }

    @Test
    fun `snapshot enqueue failure keeps the written opening but stops the journal`() {
        val local =
            StateRecorder(clock, telemetry, { "process-a" }, throwingQueue(onSnapshot = false, onTellSnapshot = true))
        local.declare(network)
        val (first, firstFile) = journals.newJournal()
        val (second, secondFile) = journals.newJournal()
        local.changePart(first, 1_000)
        local.update(update(network, "wifi"))
        assertThrows(IllegalStateException::class.java) { local.changePart(second, 2_000) }
        local.update(update(network, "none"))

        assertEquals(1L, journals.readable(firstFile).close?.lastSeq)
        assertTrue(second.stopped)
        val opened = journals.readable(secondFile)
        assertEquals(1L, opened.opening.seq)
        assertEquals(emptyList<Long>(), opened.changes.map { it.seq })
        assertEquals(StateValue("none", false), local.current().valueOf("network"))
    }

    @Test
    fun `window lookup resolves timestamps with ties going to the later change`() {
        assertSame(StateSnapshot.EMPTY, recorder.at(0))
        clock.setCurrentTime(100)
        report(network, "unknown")
        clock.setCurrentTime(200)
        report(network, "wifi")
        report(network, "none")
        assertEquals(0L, recorder.at(99)?.seq)
        assertEquals(1L, recorder.at(100)?.seq)
        assertEquals(1L, recorder.at(150)?.seq)
        assertEquals(3L, recorder.at(200)?.seq)
        assertEquals(3L, recorder.at(10_000)?.seq)
    }

    @Test
    fun `timestamps before the oldest retained snapshot resolve to null`() {
        repeat(StateLimits.WINDOW_SIZE - 1) {
            clock.setCurrentTime(1_000L + it)
            report(network, "v$it")
        }
        assertEquals(0L, recorder.at(0)?.seq)
        clock.setCurrentTime(5_000)
        report(network, "last")
        assertNull(recorder.at(0))
        assertEquals(1L, recorder.at(1_000)?.seq)
    }

    private fun report(
        declaration: StateDeclaration,
        text: String,
        generated: Boolean = false,
        dropped: Int = 0,
        attributes: Map<String, String> = emptyMap(),
    ) = recorder.update(update(declaration, text, generated, dropped, attributes))

    private fun update(
        declaration: StateDeclaration,
        text: String,
        generated: Boolean = false,
        dropped: Int = 0,
        attributes: Map<String, String> = emptyMap(),
    ) = StateUpdate(declaration, StateValue(text, generated), clock.now(), attributes, dropped)

    private fun throwingQueue(onSnapshot: Boolean, onTellSnapshot: Boolean) = object : StateEventQueue {
        override fun changeEvent(
            change: JournalRecord.Change,
            snapshot: StateSnapshot,
            previous: StateValue?,
        ): StateEvent =
            StateEvent.Change(change.seq, change.timestampMs, snapshot, {}, change.name, change.value, previous, change.attributes)

        override fun snapshotEvent(seq: Long, partStartMs: Long, snapshot: StateSnapshot): StateEvent =
            if (onSnapshot) error("snapshot") else StateEvent.Snapshot(seq, partStartMs, snapshot) {}

        override fun tell(event: StateEvent): Boolean = if (onTellSnapshot && event is StateEvent.Snapshot) error("tell") else true
    }

    private fun counts(): List<String> = telemetry.appliedLimits.map { it.first }

    private class FakeJournal(override var stopped: Boolean = false) : StateJournal {
        val offered = mutableListOf<JournalRecord>()

        override fun offer(record: JournalRecord, settlement: JournalSettlement?): Boolean {
            offered.add(record)
            return !stopped
        }

        override fun stopWithoutRecord() {
            stopped = true
        }
    }
}
