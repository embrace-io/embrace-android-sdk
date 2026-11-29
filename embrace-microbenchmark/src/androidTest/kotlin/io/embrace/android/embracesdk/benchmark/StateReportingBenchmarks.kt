package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.measureRepeated
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * What it costs the thread that reports state to report it, and what stamping a log with state costs, in the mode that makes
 * a span for each state (`v1`) and in the mode that journals state (`journaled`), for each number of states.
 *
 * The persistence worker is held for the measured stretch, so what is counted is the reporting thread's alone, which is what
 * a report waits for. A part change and a report each return with the worker never run, which is what makes holding it a
 * fair stand-in for a worker that runs elsewhere (the byte tests check that it is).
 */
@RunWith(Parameterized::class)
internal class StateReportingBenchmarks(
    private val mode: StateMode,
    private val states: Int,
) : StateBenchmarkBase() {

    private fun held() = fixture(journaledOrSpans(mode, states)).also { it.start() }

    /**
     * A change of session part in which no state changed.
     */
    @Test
    fun changeSessionPart() {
        val fixture = held()
        benchmarkRule.measureRepeated {
            fixture.changePart()
            runWithMeasurementDisabled {
                fixture.drain()
                fixture.pruneFinishedParts()
            }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * A change of session part after every state changed five times in the part.
     */
    @Test
    fun changeSessionPartAfterChanges() {
        val fixture = held()
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                fixture.changeAll(CHANGES_BEFORE_PART_CHANGE)
                fixture.drain()
                fixture.pruneFinishedParts()
            }
            fixture.changePart()
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * Fifty changes of one state, with the states declared, each in a part of its own so that no limit on a part is reached.
     */
    @Test
    fun reportChanges() {
        val fixture = held()
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled { fixture.recycle() }
            if (states > 0) {
                fixture.change(0, REPORTED_CHANGES)
            }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * One change with the persistence worker not held: idle, and free to run what it is handed. Work it was handed with a
     * delay (the mode that makes a span for each state writes a span a little after it changes) waits until the measured
     * stretch is over.
     */
    @Test
    fun reportChangeWithIdleWorker() {
        val fixture = fixture(journaledOrSpans(mode, states).copy(workerHeld = false)).also { it.start() }
        var changes = 0
        benchmarkRule.measureRepeated {
            if (states > 0) {
                fixture.change(0)
            }
            runWithMeasurementDisabled {
                fixture.settle()
                if (++changes % CHANGES_PER_PART == 0) {
                    fixture.changePart()
                    fixture.settle()
                    fixture.pruneFinishedParts()
                }
            }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * Emits a single log through the SDK's log path while every state is unchanged since the previous log.
     */
    @Test
    fun stampLog() {
        val fixture = held()
        fixture.log()
        benchmarkRule.measureRepeated {
            fixture.log()
            runWithMeasurementDisabled { fixture.discardLogs() }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * Fifty times: one change of a state, then one log.
     */
    @Test
    fun stampLogAfterChange() {
        val fixture = held()
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                fixture.recycle()
                fixture.discardLogs()
            }
            repeat(REPORTED_CHANGES) {
                if (states > 0) {
                    fixture.change(0)
                }
                fixture.log()
            }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * Loads a session part from its files for delivery, once each state has had five transitions.
     */
    @Test
    fun readSessionPart() {
        val fixture = held()
        fixture.changeAll(CHANGES_BEFORE_PART_CHANGE)
        val partId = fixture.partId()
        fixture.endPart()
        fixture.drain()
        benchmarkRule.measureRepeated {
            fixture.read(partId)
        }
        fixture.assertNoSdkErrors()
    }

    companion object {
        const val CHANGES_BEFORE_PART_CHANGE = 5
        const val REPORTED_CHANGES = 50
        const val CHANGES_PER_PART = 50

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states")
        fun parameters(): List<Array<Any>> = statePoints()
    }
}
