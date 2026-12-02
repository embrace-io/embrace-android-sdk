package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * One state change reported through v2's recorder to a real journal writer over a real part folder. With the worker held, what
 * is measured is the recorder plus the writer's queue; with the worker idle, the worker appends to the file as the benchmark runs,
 * and the allocations it makes there are counted too, since allocation counting covers every thread. v1 has no worker, so it has
 * no counterpart here; its reporting cost is in the reporting benchmarks.
 */
@RunWith(Parameterized::class)
class StateJournalWorkerBenchmarks(private val stateCount: Int) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness
    private lateinit var sessionsDir: File
    private val workerThread = HeldBenchmarkWorker()
    private var folderCount = 0
    private lateinit var folder: BenchmarkPartFolder
    private lateinit var writer: StateJournalWriter

    @Before
    fun setup() {
        sessionsDir = StateBenchmarkSetup.emptySessionsDir("journal-worker")
        harness = StateBenchmarkHarness(stateCount, StateVersion.V2)
        folder = newFolder()
        writer = harness.newJournalWriter(folder, workerThread.worker)
        harness.start(writer)
        workerThread.awaitIdle()
    }

    @After
    fun teardown() {
        workerThread.release()
        harness.endLastPart()
        workerThread.worker.submit { writer.close() }
        workerThread.awaitIdle()
        workerThread.close()
        harness.close()
        sessionsDir.deleteRecursively()
    }

    @Test
    fun reportWhileJournalWorkerBusy() {
        workerThread.hold()
        measureReports(held = true)
    }

    @Test
    fun reportWhileJournalWorkerWrites() {
        measureReports(held = false)
    }

    private fun measureReports(held: Boolean) {
        var sinceRestart = 0
        benchmarkRule.measureRepeated {
            harness.reportChange()
            if (++sinceRestart == CHANGES_BEFORE_RESTART) {
                runWithMeasurementDisabled {
                    startNextPart(held)
                    sinceRestart = 0
                }
            }
        }
    }

    /**
     * Lets the worker catch up, then moves to a new part with a journal of its own, so neither the recorder's limits nor the
     * file's size is ever reached.
     */
    private fun startNextPart(held: Boolean) {
        workerThread.release()
        workerThread.awaitIdle()
        val previousWriter = writer
        val previousFolder = folder
        folder = newFolder()
        writer = harness.newJournalWriter(folder, workerThread.worker)
        harness.restartPart(writer)
        harness.discardCompletedTelemetry()
        workerThread.worker.submit { previousWriter.close() }
        workerThread.awaitIdle()
        previousFolder.delete()
        if (held) {
            workerThread.hold()
        }
    }

    private fun newFolder(): BenchmarkPartFolder = BenchmarkPartFolder(sessionsDir, harness.clock, folderCount++)

    companion object {
        private const val CHANGES_BEFORE_RESTART = 2_000

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states")
        fun parameters(): List<Int> = StateBenchmarkSetup.stateCounts
    }
}
