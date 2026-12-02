package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * Persisting one state change in a part that already holds a given number of changes, on the benchmark's thread so that the
 * write is measured. v2 appends the change's record to a journal file that already holds the part's opening and those changes;
 * v1 writes the changed state's span, with an event for each of its changes, to the running-span file as an update.
 */
@RunWith(Parameterized::class)
class StatePersistenceBenchmarks(
    private val stateCount: Int,
    private val version: StateVersion,
    private val priorChanges: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness
    private lateinit var sessionsDir: File
    private var folderCount = 0

    private val inlineWorker = BackgroundWorker(InlineScheduledExecutorService())
    private lateinit var folder: BenchmarkPartFolder
    private var journalWriter: StateJournalWriter? = null
    private var snapshotsWriter: SpanSnapshotsWriter? = null

    @Before
    fun setup() {
        sessionsDir = StateBenchmarkSetup.emptySessionsDir("persistence")
        harness = StateBenchmarkHarness(stateCount, version)
        folder = newFolder()
        when (version) {
            StateVersion.V1 -> {
                harness.start()
                snapshotsWriter = SpanSnapshotsWriter(folder.target, harness.errorHandler)
            }
            StateVersion.V2 -> harness.start(newJournalWriter(folder))
        }
        harness.reportChanges(priorChanges)
    }

    @After
    fun teardown() {
        journalWriter?.close()
        snapshotsWriter?.close()
        harness.close()
        sessionsDir.deleteRecursively()
    }

    @Test
    fun persistOneChange() {
        when (version) {
            StateVersion.V1 -> persistStateSpanUpdate()
            StateVersion.V2 -> appendJournalRecord()
        }
    }

    private fun appendJournalRecord() {
        val records = harness.changeRecords(RECORD_POOL_SIZE, priorChanges + 1L)
        val restartEvery = StateBenchmarkSetup.changesBeforeRestart(priorChanges)
        var next = 0
        var sinceRestart = 0
        benchmarkRule.measureRepeated {
            checkNotNull(journalWriter).handOver(records[next])
            next = (next + 1) % RECORD_POOL_SIZE
            if (++sinceRestart == restartEvery) {
                runWithMeasurementDisabled {
                    startJournalInNewFolder()
                    sinceRestart = 0
                }
            }
        }
    }

    private fun persistStateSpanUpdate() {
        val writer = checkNotNull(snapshotsWriter)
        val spans: List<EmbraceSdkSpan> = List(stateCount, harness::stateSpan)
        val liveSpans = harness::liveSpanSnapshots
        var next = 0
        benchmarkRule.measureRepeated {
            val snapshot = checkNotNull(spans[next].snapshot())
            writer.append(listOf(snapshot), liveSpans)
            next = (next + 1) % stateCount
        }
    }

    /**
     * Starts the next part with a journal of its own and fills it again, so the file never grows past the measured range.
     */
    private fun startJournalInNewFolder() {
        val previousWriter = checkNotNull(journalWriter)
        val previousFolder = folder
        folder = newFolder()
        harness.restartPart(newJournalWriter(folder))
        harness.discardCompletedTelemetry()
        previousWriter.close()
        previousFolder.delete()
        harness.reportChanges(priorChanges)
    }

    private fun newFolder(): BenchmarkPartFolder = BenchmarkPartFolder(sessionsDir, harness.clock, folderCount++)

    private fun newJournalWriter(folder: BenchmarkPartFolder): StateJournalWriter =
        harness.newJournalWriter(folder, inlineWorker).also { journalWriter = it }

    companion object {
        private const val RECORD_POOL_SIZE = 20

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}-after-{2}")
        fun parameters(): List<Array<Any>> = StateBenchmarkSetup.stateCounts.flatMap { stateCount ->
            StateBenchmarkSetup.versions.flatMap { version ->
                StateBenchmarkSetup.priorChangeCounts.map { priorChanges -> arrayOf<Any>(stateCount, version, priorChanges) }
            }
        }
    }
}
