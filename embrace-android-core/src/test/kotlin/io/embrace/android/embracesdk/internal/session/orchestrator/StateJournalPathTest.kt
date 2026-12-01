package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.QueuedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.session.persistence.readStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.toChangeLogSpan
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateEventEmitter
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateReplayQueue
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * The recorder, the journal file and the span built from it, joined as the SDK joins them but without the rest of it.
 */
internal class StateJournalPathTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var recorder: StateRecorder
    private lateinit var partDir: File

    private val network = StateDeclaration("network", 100)
    private val power = StateDeclaration("power", 100)
    private val screen = StateDeclaration("screen-automatic", 1000)

    @Before
    fun setUp() {
        clock = FakeClock()
        telemetry = FakeInternalTelemetryService()
        recorder = StateRecorder(clock, telemetry)
        listOf(network, power, screen).forEach(recorder::onDeclaration)
        partDir = tempFolder.newFolder("part")
    }

    @Test
    fun `onUpdate does not throw when the executor is closed or rejects, and state_journal_stopped is counted`() {
        // WorkerThreadPoolImpl after close(): submit() returns a cancelled Future instead of throwing
        val pool = WorkerThreadPoolImpl(FakeErrorHandler())
        val closed = pool.backgroundWorker(Worker.Background.SessionPersistenceWorker)
        pool.close()
        recorder.beginJournal(journal(closed), clock.now())
        report(network, "wifi")
        assertEquals("wifi", recorder.current().valueOf("network")?.text)
        assertEquals(1, stops())

        // a worker that throws
        val throwing = ScheduledThreadPoolExecutor(1).apply { shutdown() }
        recorder.beginJournal(journal(BackgroundWorker(throwing)), clock.now())
        report(network, "none")
        assertEquals("none", recorder.current().valueOf("network")?.text)
        assertEquals(2, stops())
        assertFalse(journalFile().exists())

        // a new journal on a working executor is written normally
        recorder.beginJournal(journal(fakeBackgroundWorker()), clock.now())
        report(network, "wifi")
        val contents = readStateJournal(partDir) as ReadStateJournal.Contents
        assertEquals(2L, contents.lastListedValues().sequence - 1)
        assertEquals(2, stops())
    }

    @Test
    fun `a write failure found after the next journal has begun is counted once`() {
        // the first part's records wait on a held worker, and its file will turn out to be unopenable
        val held = BlockingScheduledExecutorService(clock, true)
        val first = QueuedStateJournal(
            worker = BackgroundWorker(held),
            writerProvider = { null },
            onStopped = recorder::onJournalStopped,
        )
        recorder.beginJournal(first, clock.now())
        report(network, "wifi")
        recorder.beginJournal(journal(fakeBackgroundWorker()), clock.now())
        assertEquals(0, stops())

        // only now does anything try to write the first part's records
        held.runCurrentlyBlocked()
        assertEquals(1, stops())

        // the journal in progress is unaffected
        report(network, "none")
        recorder.endJournal()
        val contents = readStateJournal(partDir) as ReadStateJournal.Contents
        assertFalse(contents.stopped)
        assertEquals("none", contents.lastListedValues().valueOf("network")?.text)
        assertEquals(1, stops())
    }

    @Test
    fun `a Change polled by an ending drain before its own submit is rejected still reaches the emitter`() {
        val events = CopyOnWriteArrayList<Long>()
        val emitter = object : StateEventEmitter {
            override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?) {
                events.add(change.sequence)
            }

            override fun emitSnapshot(open: StateJournalRecord.Open) = Unit
        }
        recorder = StateRecorder(clock, telemetry)
        recorder.replay = StateReplayQueue(fakeBackgroundWorker(), emitter, telemetry, FakeErrorHandler(), false)
        recorder.onDeclaration(network)

        // the writing thread waits before its second look at the queue until the change is in it, and the reporting thread
        // waits, with the change queued and nothing yet scheduled for it, until that pass has finished and the executor is shut
        val writerThread = ScheduledThreadPoolExecutor(1)
        val changeQueued = CountDownLatch(1)
        val passFinishing = CountDownLatch(1)
        val queue = object : ConcurrentLinkedQueue<StateJournalRecord>() {
            private val adds = AtomicInteger()
            private val polls = AtomicInteger()

            override fun add(element: StateJournalRecord): Boolean {
                val added = super.add(element)
                if (adds.incrementAndGet() == 2) {
                    changeQueued.countDown()
                    assertTrue(passFinishing.await(10, TimeUnit.SECONDS))
                    writerThread.shutdown()
                }
                return added
            }

            override fun poll(): StateJournalRecord? {
                if (polls.incrementAndGet() == 2) {
                    assertTrue(changeQueued.await(10, TimeUnit.SECONDS))
                }
                return super.poll()
            }

            override fun isEmpty(): Boolean {
                passFinishing.countDown()
                return super.isEmpty()
            }
        }
        val journal = journal(BackgroundWorker(writerThread))
        QueuedStateJournal::class.java.getDeclaredField("queue").apply { isAccessible = true }.set(journal, queue)

        recorder.beginJournal(journal, clock.now())
        report(network, "wifi")
        assertTrue(writerThread.awaitTermination(10, TimeUnit.SECONDS))

        // the change is in the file and has its event, and the failed hand-over is the stop
        val afterFailure = readStateJournal(partDir) as ReadStateJournal.Contents
        assertEquals("wifi", afterFailure.lastListedValues().valueOf("network")?.text)
        assertEquals(listOf(1L), events)
        assertEquals(1, stops())
        assertEquals(0, eventsLeftOut())

        // a later change and the part's end add nothing to the file, make no event and are not counted
        report(network, "none")
        recorder.endJournal()
        val atEnd = readStateJournal(partDir) as ReadStateJournal.Contents
        assertEquals("wifi", atEnd.lastListedValues().valueOf("network")?.text)
        assertFalse(atEnd.closed)
        assertEquals(listOf(1L), events)
        assertEquals(1, stops())
        assertEquals(0, eventsLeftOut())
    }

    @Test
    fun `1200 changes of 100 random characters compress to well under the upload limit`() {
        val random = Random(1)
        fun value() = String(CharArray(100) { VALUE_CHARS[random.nextInt(VALUE_CHARS.length)] })
        recorder.beginJournal(journal(fakeBackgroundWorker()), clock.now())
        repeat(1_000) { report(screen, value()) }
        repeat(100) { report(network, value()) }
        repeat(100) { report(power, value()) }
        repeat(50) { report(screen, value()) }
        recorder.endJournal()

        val journal = readStateJournal(partDir) as ReadStateJournal.Contents
        val sessionSpan = Span(
            traceId = "0".repeat(32),
            spanId = "1".repeat(16),
            name = "emb-session",
            startTimeNanos = 1,
            endTimeNanos = 2,
            attributes = listOf(Attribute("emb.type", "ux.session"), Attribute("emb.session_part_id", "A".repeat(32))),
        )
        val changeLog = checkNotNull(journal.toChangeLogSpan(sessionSpan))
        assertEquals(1_200, changeLog.events?.size)
        assertEquals("50", changeLog.attributes?.single { it.key == "emb.app.state.dropped_changes" }?.data)

        val envelope = Envelope(data = SessionPartPayload(spans = listOf(sessionSpan, changeLog)))
        val compressed = ByteArrayOutputStream()
        EmbraceSerializer().toJson(envelope, Envelope.sessionEnvelopeSerializer, GZIPOutputStream(compressed))
        assertTrue("compressed to ${compressed.size()} bytes", compressed.size() < MAX_UPLOAD_BYTES)
        assertTrue(journalFile().length() < MAX_UPLOAD_BYTES)
    }

    private fun journal(worker: BackgroundWorker) = QueuedStateJournal(
        worker = worker,
        writerProvider = { StateJournalWriter(FileStateJournalStorage(journalFile())) },
        onStopped = recorder::onJournalStopped,
    )

    private fun journalFile() = File(partDir, "state_journal.pb")

    private fun report(state: StateDeclaration, value: String) {
        recorder.onUpdate(StateUpdate(state, StateValue.of(value), clock.now()))
    }

    private fun stops() = telemetry.appliedLimits.count { it == StateCounts.JOURNAL_STOPPED to AppliedLimitType.DROP }

    private fun eventsLeftOut() = telemetry.appliedLimits.count {
        it == StateCounts.EVENT_LEFT_OUT to AppliedLimitType.DROP
    }

    private companion object {
        const val MAX_UPLOAD_BYTES = 3 * 1024 * 1024
        const val VALUE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    }
}
