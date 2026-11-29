package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Allocations for persisting one more change after [history] changes already made, on the calling thread.
 *
 * The new way appends one change record to the state journal, written on the calling thread through a worker that runs
 * tasks inline. The old way snapshots the state's span, which holds every change made to it, and writes the snapshot again
 * as the old persistence does, replacing the file. The recording is started over every few iterations.
 */
@RunWith(Parameterized::class)
class StatePersistBenchmarks(
    private val mode: String,
    private val stateCount: Int,
    private val history: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var rig: StateRig
    private lateinit var rebuilds: Rebuilds
    private lateinit var journal: StateJournalWriter
    private lateinit var snapshotsWriter: SpanSnapshotsWriter
    private var nextSeq = 0L
    private var record: JournalRecord.Change? = null

    private val oldWay: Boolean
        get() = mode == "OLD"

    @Before
    fun setup() {
        rig = StateRig(StateMode.valueOf(mode), stateCount, WorkerKind.INLINE, scratchDir("persist"))
        rebuilds = Rebuilds(iterationsPerRebuild(history)) {
            if (oldWay) {
                rig.resetState()
                rig.newPartDirectory()
                repeat(history) { rig.change() }
                snapshotsWriter = SpanSnapshotsWriter(rig.target(), rig.errorHandler)
            } else {
                // the journal alone: the recorder is not part of what is measured
                rig.resetState()
                rig.newPartDirectory()
                journal = rig.newWriter()
                journal.append(
                    JournalRecord.Open(
                        rig.clock.now(),
                        0,
                        List(stateCount) { JournalValue("state-$it", "initial", false) },
                        emptyList(),
                    ),
                )
                nextSeq = 1
                repeat(history) { journal.append(nextChange()) }
            }
        }
    }

    @After
    fun tearDown() = rig.close()

    private fun nextChange(): JournalRecord.Change {
        val seq = nextSeq++
        return JournalRecord.Change(
            seq = seq,
            timeMs = rig.clock.now(),
            name = "state-${seq % stateCount}",
            value = if (seq % 2 == 0L) StateRig.VALUE_A else StateRig.VALUE_B,
            generated = false,
            attributes = emptyList(),
        )
    }

    @Test
    fun persistOneChange() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                rebuilds.ifDue()
                if (oldWay) {
                    rig.change()
                } else {
                    record = nextChange()
                }
            }
            if (oldWay) {
                val snapshot = checkNotNull(rig.stateSpan(rig.lastChanged).snapshot())
                snapshotsWriter.write(listOf(snapshot))
            } else {
                journal.append(checkNotNull(record))
            }
        }
        if (oldWay) {
            val events = rig.stateSpan(rig.lastChanged).snapshot()?.events?.size ?: 0
            assertTrue("span holds only $events events", events >= history / stateCount)
        } else {
            assertTrue("journal stopped", !journal.isStopped)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states-after-{2}")
        fun parameters(): List<Array<Any>> = listOf("NEW", "OLD").flatMap { mode ->
            listOf(3, 10).flatMap { states ->
                listOf(50, 500, 1_500, 5_000).map { arrayOf<Any>(mode, states, it) }
            }
        }
    }
}
