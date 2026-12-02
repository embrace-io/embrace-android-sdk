package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * What state capture does on the calling thread when one part ends and the next starts. v1 ends every state's span and starts
 * one for each state in the new part; v2 makes the new part's journal writer and switches the recorder to it, which queues the
 * old journal's close and the new one's opening. v2's writer works on a worker held busy, so its file writes are not measured.
 * The session part span is rolled over between the two halves with measurement off, as both versions share that work.
 */
@RunWith(Parameterized::class)
class StatePartChangeBenchmarks(
    private val stateCount: Int,
    private val version: StateVersion,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness
    private lateinit var sessionsDir: File
    private val heldWorker = HeldBenchmarkWorker()
    private var folderCount = 0

    // writers made since the worker was last released, and the folders each will write to, made ahead so neither is measured
    private val writers = arrayOfNulls<StateJournalWriter>(PARTS_BEFORE_RELEASE)
    private var folders: List<BenchmarkPartFolder> = emptyList()
    private var nextPart = 0
    private var openFolder: BenchmarkPartFolder? = null
    private val unusedJournal = DiscardingStateJournal()

    @Before
    fun setup() {
        sessionsDir = StateBenchmarkSetup.emptySessionsDir("part-change")
        harness = StateBenchmarkHarness(stateCount, version)
        when (version) {
            StateVersion.V1 -> harness.start()
            StateVersion.V2 -> {
                val first = BenchmarkPartFolder(sessionsDir, harness.clock, folderCount++)
                openFolder = first
                harness.start(harness.newJournalWriter(first, heldWorker.worker))
                folders = newFolders()
                heldWorker.hold()
            }
        }
    }

    @After
    fun teardown() {
        heldWorker.release()
        harness.endLastPart()
        heldWorker.awaitIdle()
        heldWorker.close()
        harness.close()
        sessionsDir.deleteRecursively()
    }

    @Test
    fun changeOfPartWithIdleStates() {
        measurePartChanges(changesBeforeEach = 0)
    }

    @Test
    fun changeOfPartAfterFiveChangesEach() {
        measurePartChanges(changesBeforeEach = stateCount * 5)
    }

    private fun measurePartChanges(changesBeforeEach: Int) {
        benchmarkRule.measureRepeated {
            if (changesBeforeEach > 0) {
                runWithMeasurementDisabled { harness.reportChanges(changesBeforeEach) }
            }
            harness.endPart()
            runWithMeasurementDisabled { harness.rollSessionSpan() }
            harness.startPart(nextJournal())
            if (nextPart == PARTS_BEFORE_RELEASE) {
                runWithMeasurementDisabled { releaseWrites() }
            }
        }
    }

    private fun nextJournal(): StateJournal {
        if (version == StateVersion.V1) {
            return unusedJournal
        }
        val index = nextPart++
        val writer = harness.newJournalWriter(folders[index], heldWorker.worker)
        writers[index] = writer
        return writer
    }

    /**
     * Lets the held worker write what queued, closes every writer but the one now open, and deletes their folders.
     */
    private fun releaseWrites() {
        heldWorker.release()
        val count = nextPart
        nextPart = 0
        val closing = ArrayList<StateJournalWriter>(count)
        for (index in 0 until count - 1) {
            closing.add(checkNotNull(writers[index]))
        }
        closing.forEach { writer -> heldWorker.worker.submit { writer.close() } }
        heldWorker.awaitIdle()
        openFolder?.delete()
        for (index in 0 until count - 1) {
            folders[index].delete()
        }
        openFolder = folders[count - 1]
        writers.fill(null)
        folders = newFolders()
        heldWorker.hold()
    }

    private fun newFolders(): List<BenchmarkPartFolder> =
        List(PARTS_BEFORE_RELEASE) { BenchmarkPartFolder(sessionsDir, harness.clock, folderCount++) }

    companion object {
        private const val PARTS_BEFORE_RELEASE = 200

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}")
        fun parameters(): List<Array<Any>> = StateBenchmarkSetup.stateCounts.flatMap { stateCount ->
            StateBenchmarkSetup.versions.map { version -> arrayOf<Any>(stateCount, version) }
        }
    }
}
