package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.journal.AppendCallback
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ScheduledExecutorService

internal class StateRecorderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var events: FakeEventQueue
    private lateinit var recorder: StateRecorder
    private lateinit var network: StateDeclaration
    private lateinit var screen: StateDeclaration

    @Before
    fun setUp() {
        clock = FakeClock()
        telemetry = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        events = FakeEventQueue()
        recorder = StateRecorder(clock, telemetry, errorHandler, events, globalLimit = 6)
        network = declare("network", limit = 3)
        screen = declare("screen", limit = 100, keys = listOf("frames"))
    }

    @Test
    fun `each change of any state gets the next sequence number and swaps in a new immutable snapshot`() {
        val before = recorder.current()
        report(network, "wifi")
        report(screen, "Home")
        report(network, "none")

        val snapshot = recorder.current()
        assertEquals(3L, snapshot.seq)
        assertEquals("none", snapshot.value(snapshot.indexOf("network")))
        assertEquals("Home", snapshot.value(snapshot.indexOf("screen")))
        assertEquals(listOf("network", "screen"), List(snapshot.size) { snapshot.name(it) })
        assertSame(StateSnapshot.EMPTY, before)
        assertEquals(0, before.size)
    }

    @Test
    fun `a repeat takes no number, and one that carries no drops is counted as a fault`() {
        report(network, "wifi")
        report(network, "wifi")
        report(network, "wifi", drops = 2)
        assertEquals(1L, recorder.current().seq)
        assertEquals(1, telemetry.count(StateRecorder.REPEAT))
    }

    @Test
    fun `an update for a name never declared, or carrying a declaration that was not accepted, changes nothing`() {
        recorder.onUpdate(update(StateDeclaration("ghost", 100, emptyList(), null), "x"))
        recorder.onUpdate(update(StateDeclaration("network", 100, emptyList(), null), "x"))
        assertEquals(0L, recorder.current().seq)
        assertEquals(2, telemetry.count(StateRecorder.UNDECLARED))
    }

    @Test
    fun `declarations with an invalid or duplicate name are refused, and at most seven allowed keys are kept`() {
        declare("Bad Name")
        declare("")
        declare("x".repeat(101))
        declare("network")
        assertEquals(4, telemetry.count(StateRecorder.DECLARATION))

        val keys =
            listOf("emb.app.state.x", "emb.state.y", "emb.state", "emb.app.state", "a", "a", "b", "c", "d", "e", "f", "g", "h")
        val wide = declare("wide", keys = keys)
        val sink = FakeSink()
        recorder.begin(sink, 0)
        report(wide, "v", attributes = keys.associateWith { "1" })
        val change = sink.records.filterIsInstance<JournalRecord.Change>().single()
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), change.attributes.map { it.key })

        val zero = declare("zero", limit = -5)
        report(zero, "v")
        assertTrue(sink.records.filterIsInstance<JournalRecord.Change>().none { it.name == "zero" })
    }

    @Test
    fun `a change with no journal open keeps its number and value, and is counted in the next journal's opening`() {
        report(network, "wifi")
        report(network, "none")
        report(screen, "Home")
        val sink = FakeSink()
        recorder.begin(sink, 1000)

        val open = sink.records.single() as JournalRecord.Open
        assertEquals(3L, open.initialSeq)
        assertEquals(1000L, open.startTimeMs)
        assertEquals(listOf("network=none", "screen=Home"), open.values.map { "${it.name}=${it.value}" })
        assertEquals(listOf("network:2", "screen:1"), open.notInSessionCounts.map { "${it.name}:${it.count}" })
    }

    @Test
    fun `a limit refuses a change after the value is replaced, records the first refusal once, and the numbers skip`() {
        val sink = FakeSink()
        recorder.begin(sink, 0)
        repeat(5) { report(network, "n$it") }
        report(screen, "Home")

        val changes = sink.records.filterIsInstance<JournalRecord.Change>()
        assertEquals(listOf(1L, 2L, 3L, 6L), changes.map { it.seq })
        val limits = sink.records.filterIsInstance<JournalRecord.LimitReached>()
        assertEquals(1, limits.size)
        assertEquals("network", limits.single().stateName)
        assertEquals(4L, limits.single().seq)
        assertEquals("n4", recorder.current().value(recorder.current().indexOf("network")))
        assertEquals(2, telemetry.count(StateRecorder.OWN_LIMIT))
        assertTrue(sink.records.indexOf(limits.single()) < sink.records.indexOf(changes.last()))
    }

    @Test
    fun `the global limit counts listed changes alone and is recorded once`() {
        val other = declare("other", limit = 100)
        val sink = FakeSink()
        recorder.begin(sink, 0)
        repeat(4) { report(network, "n$it") }
        repeat(6) { report(other, "o$it") }

        val listed = sink.records.filterIsInstance<JournalRecord.Change>()
        assertEquals(6, listed.size)
        val global = sink.records.filterIsInstance<JournalRecord.LimitReached>().single { it.stateName == null }
        assertEquals(6, global.limit)
        assertEquals(3, telemetry.count(StateRecorder.GLOBAL_LIMIT))
    }

    @Test
    fun `a journal closes with refusals and drops held apart, the final values and each refused state's last number`() {
        val sink = FakeSink()
        recorder.begin(sink, 0)
        repeat(5) { report(network, "n$it") }
        report(screen, "Home", drops = 2)
        report(screen, "Home", drops = 1)
        recorder.end()

        val close = sink.records.last() as JournalRecord.Close
        assertEquals(6L, close.lastSeq)
        assertEquals(2, close.refusedTotal)
        val net = close.states.single { it.name == "network" }
        assertEquals(2, net.refused)
        assertEquals(0, net.drops)
        assertEquals(3, net.ownLimit)
        assertEquals("n4", net.finalValue?.value)
        assertEquals(5L, net.finalSeq)
        val scr = close.states.single { it.name == "screen" }
        assertEquals(0, scr.refused)
        assertEquals(3, scr.drops)
        assertNull(scr.finalValue)
    }

    @Test
    fun `switching journals closes the current one and opens the next atomically, resetting counters`() {
        val first = FakeSink()
        val second = FakeSink()
        recorder.begin(first, 0)
        repeat(4) { report(network, "n$it") }
        recorder.switchTo(second, 100)
        report(network, "after")

        assertTrue(first.records.last() is JournalRecord.Close)
        val open = second.records.first() as JournalRecord.Open
        assertEquals(4L, open.initialSeq)
        assertTrue(open.notInSessionCounts.isEmpty())
        assertEquals(5L, (second.records.last() as JournalRecord.Change).seq)
    }

    @Test
    fun `a time is resolved against the window, a tie takes the later snapshot, and an older time is unknown`() {
        val small = StateRecorder(clock, telemetry, errorHandler, null, windowSize = 4)
        val decl = StateDeclaration("network", 100, emptyList(), null)
        small.onDeclaration(decl)
        val t0 = clock.now()
        clock.tick(10)
        small.onUpdate(update(decl, "a"))
        val t1 = clock.now()
        clock.tick(10)
        small.onUpdate(update(decl, "b"))
        small.onUpdate(update(decl, "c"))

        assertEquals(0L, small.snapshotAt(t0)?.seq)
        assertEquals(1L, small.snapshotAt(t1)?.seq)
        assertEquals(3L, small.snapshotAt(clock.now())?.seq)
        assertEquals(3L, small.snapshotAt(clock.now() + 50)?.seq)

        clock.tick(10)
        small.onUpdate(update(decl, "d"))
        assertNull(small.snapshotAt(t0))
        assertEquals(1L, small.snapshotAt(t1)?.seq)
    }

    @Test
    fun `a journal that cannot take a record, or reports that it stopped, is counted once and gets nothing more`() {
        val refusing = FakeSink(acceptAfter = 1)
        recorder.begin(refusing, 0)
        report(network, "a")
        report(network, "b")
        recorder.end()
        assertEquals(1, telemetry.count(StateRecorder.JOURNAL_STOPPED))
        assertEquals(1, refusing.records.size)

        val stopping = FakeSink()
        recorder.begin(stopping, 0)
        stopping.stopListener?.invoke()
        stopping.stopListener?.invoke()
        report(network, "c")
        recorder.end()
        assertEquals(2, telemetry.count(StateRecorder.JOURNAL_STOPPED))
        assertTrue(stopping.records.none { it is JournalRecord.Change || it is JournalRecord.Close })
    }

    @Test
    fun `a report carries on and the journal halts when records cannot reach a closed pool or an executor that throws`() {
        val pool = WorkerThreadPoolImpl(errorHandler)
        pool.close()
        val throwing = Proxy.newProxyInstance(
            ScheduledExecutorService::class.java.classLoader,
            arrayOf(ScheduledExecutorService::class.java),
        ) { _, _, _ -> throw IllegalStateException("refused") } as ScheduledExecutorService
        val workers =
            listOf(pool.backgroundWorker(Worker.Background.SessionPersistenceWorker), BackgroundWorker(throwing))
        workers.forEachIndexed { i, worker ->
            val directory = SessionPartDirectory(1_700_000_000_000 + i, "uuid", "user", "part$i")
            val sessionsDir = tempFolder.newFolder("parts$i")
            val writer =
                StateJournalWriter(SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }, worker, errorHandler)
            recorder.begin(writer, 0)
            report(network, "after-$i")
            assertEquals("after-$i", recorder.current().let { it.value(it.indexOf("network")) })
            recorder.end()
            assertTrue(writer.isStopped)
            assertTrue(File(sessionsDir, directory.dirName).listFiles().orEmpty().isEmpty())
        }
        assertEquals(2, telemetry.count(StateRecorder.JOURNAL_STOPPED))
    }

    @Test
    fun `events are made only for listed changes, are left out when too many wait, and a snapshot opens a part with values`() {
        report(network, "wifi")
        val sink = FakeSink()
        recorder.begin(sink, 500)
        assertEquals(listOf("snapshot 500 1"), events.made)

        report(network, "none")
        events.leaveOut = true
        report(network, "wifi")
        events.leaveOut = false
        repeat(3) { report(network, "x$it") }

        assertEquals(
            listOf("snapshot 500 1", "change 2 network=none prev=wifi", "change 4 network=x0 prev=wifi"),
            events.made,
        )
        assertEquals(1, telemetry.count(StateRecorder.EVENT_LEFT_OUT))
    }

    @Test
    fun `a journal that begins while another is open closes it first and tracks an error`() {
        val first = FakeSink()
        recorder.begin(first, 0)
        recorder.begin(FakeSink(), 10)
        assertTrue(first.records.last() is JournalRecord.Close)
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `a hosted report is routed to the declaring data source, or counted when none matches`() {
        val received = mutableListOf<String>()
        val hosted = StateDeclaration("hosted", 100, emptyList()) { value, time -> received.add("$value@$time") }
        recorder.onDeclaration(hosted)
        recorder.onHostedReport("hosted", "Cart", 5)
        recorder.onHostedReport("network", "wifi", 5)
        recorder.onHostedReport("ghost", "x", 5)
        assertEquals(listOf("Cart@5"), received)
        assertEquals(2, telemetry.count(StateRecorder.UNDECLARED))
    }

    private fun declare(name: String, limit: Int = 100, keys: List<String> = emptyList()): StateDeclaration =
        StateDeclaration(name, limit, keys, null).also(recorder::onDeclaration)

    private fun report(
        declaration: StateDeclaration,
        value: String,
        drops: Int = 0,
        attributes: Map<String, String> = emptyMap(),
    ) {
        clock.tick(1)
        recorder.onUpdate(update(declaration, value, drops, attributes))
    }

    private fun update(
        declaration: StateDeclaration,
        value: String,
        drops: Int = 0,
        attributes: Map<String, String> = emptyMap(),
    ) = StateUpdate(declaration, value, false, clock.now(), attributes, drops)

    private fun FakeInternalTelemetryService.count(type: String): Int = appliedLimits.count { it.first == type }

    private class FakeSink(private val acceptAfter: Int = Int.MAX_VALUE) : StateJournalSink {
        val records = mutableListOf<JournalRecord>()
        override var stopListener: (() -> Unit)? = null

        override fun append(record: JournalRecord, callback: AppendCallback?): Boolean {
            if (records.size >= acceptAfter) {
                callback?.onDropped()
                return false
            }
            records.add(record)
            callback?.onAppended()
            return true
        }
    }

    private class FakeEventQueue : StateEventQueue {
        val made = mutableListOf<String>()
        var leaveOut = false

        override fun changeEvent(record: JournalRecord.Change, snapshot: StateSnapshot, previous: JournalValue?): AppendCallback? {
            if (leaveOut) {
                return null
            }
            return callback("change ${record.seq} ${record.name}=${record.value} prev=${previous?.value}")
        }

        override fun snapshotEvent(partStartTimeMs: Long, snapshot: StateSnapshot): AppendCallback =
            callback("snapshot $partStartTimeMs ${snapshot.seq}")

        private fun callback(description: String) = object : AppendCallback {
            override fun onAppended() {
                made.add(description)
            }

            override fun onDropped() {
            }
        }
    }
}
