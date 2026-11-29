package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.otel.state.StateExportConfig
import io.embrace.android.embracesdk.internal.otel.state.StateLogStamp
import io.embrace.android.embracesdk.internal.otel.state.StateLogStamper
import io.embrace.android.embracesdk.internal.otel.state.StateRendering
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.PartStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalResult
import io.embrace.android.embracesdk.internal.session.persistence.buildChangeLogSpan
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateNames
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * What it costs, in objects allocated and in time, to record state: to report a change, to write it to the journal, to change the
 * session part, to stamp a log, to read a part back and to replay a change, with 3 and with 10 states.
 *
 * Time means something only on a real device. Allocation counts mean the same on an emulator.
 *
 * Where a benchmark measures the thread that reports a change or changes the part, the worker that writes the journal is held for the
 * measured stretch, so that the figure is that thread's alone. Between measured stretches, outside the measurement, the held work is
 * let run, so that what is queued does not pile up. The part a change is made in has some changes in it before the measurement
 * starts, as the name says, and is made again after a quarter as many more, and never fewer than 64.
 */
@RunWith(Parameterized::class)
class AppStateBenchmarks(private val states: Int) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var fixture: RecordingFixture

    @Before
    fun setUp() {
        fixture = RecordingFixture(states)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    // reporting one change through a data source and the recorder, with a journal open and its worker held

    @Test
    fun reportChange() = reportChangeAfter(0)

    @Test
    fun reportChangeAfter50Changes() = reportChangeAfter(50)

    @Test
    fun reportChangeAfter500Changes() = reportChangeAfter(500)

    @Test
    fun reportChangeAfter1500Changes() = reportChangeAfter(1_500)

    @Test
    fun reportChangeAfter5000Changes() = reportChangeAfter(5_000)

    private fun reportChangeAfter(priorChanges: Int) {
        val period = refreshPeriod(priorChanges)
        fixture.startPart(priorChanges)
        fixture.settle()
        var count = 0
        benchmarkRule.measureRepeated {
            fixture.report()
            if (++count % period == 0) {
                runWithMeasurementDisabled {
                    fixture.startPart(priorChanges)
                    fixture.settle()
                }
            }
        }
    }

    // one write to the journal, which is the persistence worker's

    @Test
    fun appendToJournalAfter50Changes() = appendToJournalAfter(50)

    @Test
    fun appendToJournalAfter500Changes() = appendToJournalAfter(500)

    @Test
    fun appendToJournalAfter1500Changes() = appendToJournalAfter(1_500)

    @Test
    fun appendToJournalAfter5000Changes() = appendToJournalAfter(5_000)

    private fun appendToJournalAfter(priorChanges: Int) {
        val period = refreshPeriod(priorChanges)
        fixture.startPart(priorChanges)
        fixture.settle()
        var count = 0
        benchmarkRule.measureRepeated {
            // one record is queued, outside the measurement, and the measured stretch is the write of it
            runWithMeasurementDisabled {
                if (++count % period == 0) {
                    fixture.startPart(priorChanges)
                    fixture.settle()
                }
                fixture.report()
            }
            checkNotNull(fixture.currentJournal).drain()
        }
    }

    // a session part change: the journal of the part that ends is closed and the next one's opened

    @Test
    fun changeSessionPartWithNoStateChanged() = changeSessionPart(changesEachState = 0)

    @Test
    fun changeSessionPartAfterEachStateChanged5Times() = changeSessionPart(changesEachState = 5)

    private fun changeSessionPart(changesEachState: Int) {
        var journals = arrayOfNulls<PartStateJournal>(PART_BATCH)
        var dirs = arrayOfNulls<File>(PART_BATCH)
        var next = PART_BATCH
        fixture.startPart(0)
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                if (next == PART_BATCH) {
                    fixture.adopt(journals, dirs, if (journals[0] == null) 0 else PART_BATCH)
                    fixture.settle()
                    journals = arrayOfNulls(PART_BATCH)
                    dirs = Array(PART_BATCH) { fixture.newDir() }
                    next = 0
                }
                repeat(changesEachState * states) { fixture.report() }
            }
            val journal = PartStateJournal(
                file = StateJournalFile(checkNotNull(dirs[next])),
                worker = fixture.journalWorker.worker,
                counter = StateCounter.NONE,
                onProgress = NO_PROGRESS,
            )
            fixture.recorder.switchJournal(journal, fixture.clock.now())
            journals[next++] = journal
        }
    }

    // reading a part back for delivery

    @Test
    fun readPartAfterEachStateChanged5Times() {
        fixture.startPart(0)
        repeat(5 * states) { fixture.report() }
        fixture.recorder.endJournal()
        fixture.settle()
        val dir = checkNotNull(fixture.currentDir)
        val sessionSpan = Span(
            traceId = "0af7651916cd43dd8448eb211c80319c",
            spanId = "b7ad6b7169203331",
            name = "emb-session-part",
            startTimeNanos = 1_000_000_000L,
            endTimeNanos = 2_000_000_000L,
            attributes = listOf(Attribute("emb.session_part_id", "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11")),
        )
        assertEquals(5 * states, readChangeLog(dir, sessionSpan)?.events?.size)
        benchmarkRule.measureRepeated {
            readChangeLog(dir, sessionSpan)
        }
    }

    private fun readChangeLog(dir: File, sessionSpan: Span): Span? {
        val read = StateJournalReader.read(dir) as StateJournalResult.Read
        return buildChangeLogSpan(read.readout, sessionSpan)
    }

    // stamping one log: the packed form for Embrace's payload, and the plain form for an app's exporter on top of it

    @Test
    fun stampLogPackedWhenNoStateChanged() {
        val stamper = stamper()
        val record = logs().next()
        checkNotNull(stamper.stamp(record)) { "a log is stamped" }
        benchmarkRule.measureRepeated {
            stamped = stamper.stamp(record)
        }
    }

    @Test
    fun stampLogPackedAndPlainWhenNoStateChanged() {
        val stamper = stamper()
        val logs = logs()
        warmUp(stamper, logs)
        var record = logs.next()
        benchmarkRule.measureRepeated {
            // the plain form is written on the record, so each stamp is made on a record that has none yet
            runWithMeasurementDisabled { record = logs.next() }
            stamped = stamper.stampAndApply(record)
        }
    }

    @Test
    fun stampFirstLogPackedAfterAChange() {
        val stamper = stamper()
        val record = logs().next()
        fixture.startPart(0)
        var count = 0
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled { reportAndSettleEvery(REFRESH_REPORTS, ++count) }
            stamped = stamper.stamp(record)
        }
    }

    @Test
    fun stampFirstLogPackedAndPlainAfterAChange() {
        val stamper = stamper()
        val logs = logs()
        warmUp(stamper, logs)
        fixture.startPart(0)
        var record = logs.next()
        var count = 0
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                reportAndSettleEvery(REFRESH_REPORTS, ++count)
                record = logs.next()
            }
            stamped = stamper.stampAndApply(record)
        }
    }

    private fun reportAndSettleEvery(period: Int, count: Int) {
        if (count % period == 0) {
            fixture.startPart(0)
            fixture.settle()
        }
        fixture.report()
    }

    private var stamped: StateLogStamp? = null

    private fun stamper() = StateLogStamper(StateExportConfig(fixture.recorder, StateRendering.ASSOCIATION, appHasLogReceiver = true))

    private fun StateLogStamper.stampAndApply(record: ReadWriteLogRecord): StateLogStamp? {
        val stamp = stamp(record)
        stamp?.applyToRecord?.invoke(record)
        return stamp
    }

    /**
     * Stamps a record once and makes sure that it was stamped, so that what the first stamp builds is not in what is measured.
     */
    private fun warmUp(stamper: StateLogStamper, logs: LogRecords) {
        val record = logs.next()
        checkNotNull(stamper.stampAndApply(record)) { "a log is stamped" }
        assertEquals("the plain form is written on the record", true, record.attributes.keys.any { it.startsWith(StateNames.VALUE_PREFIX) })
    }

    private fun logs() = LogRecords(fixture)

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun parameters(): List<Array<Any>> = listOf(arrayOf(3), arrayOf(10))

        private const val PART_BATCH = 64
        private const val REFRESH_REPORTS = 4_096
        private val NO_PROGRESS: () -> Unit = {}

        private fun refreshPeriod(priorChanges: Int): Int = maxOf(priorChanges / 4, 64)
    }
}
