package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.measureRepeated
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The cost of a transition in a session part that already holds many, in the mode that makes a span for each state (`v1`,
 * with its limit on changes lifted) and in the mode that journals state (`journaled`).
 *
 * Three states are declared and the changes are all of one of them. The span of a state in the mode that makes one takes
 * [SPAN_EVENT_LIMIT] events at most, so the rows it cannot hold are skipped where a benchmark has to make changes that the
 * span would refuse.
 */
@RunWith(Parameterized::class)
internal class StateChangesAfterManyBenchmarks(
    private val mode: StateMode,
    private val alreadyMade: Int,
) : StateBenchmarkBase() {

    private fun fixture() = fixture(journaledOrSpans(mode, STATES, LIMIT)).also { it.start() }

    /**
     * 100 transitions of a single state, in a part that already holds [alreadyMade].
     */
    @Test
    fun reportChangesAfterMany() {
        assumeTrue(
            "a span takes at most $SPAN_EVENT_LIMIT events",
            mode == StateMode.JOURNALED || alreadyMade + REPORTED_CHANGES <= SPAN_EVENT_LIMIT,
        )
        val fixture = fixture()
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                fixture.recycle()
                fixture.change(0, alreadyMade)
                fixture.drain()
            }
            fixture.change(0, REPORTED_CHANGES)
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * A single disk write by the persistence worker, for one transition reported on top of [alreadyMade] earlier ones. In the mode that journals state it appends one record, and in the mode that makes a span for each state
     * it writes the state's span again, which holds every change so far up to the span's limit.
     */
    @Test
    fun persistChange() {
        val fixture = fixture()
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                fixture.recycle()
                fixture.change(0, alreadyMade)
                fixture.drain()
                fixture.change(0)
            }
            fixture.workers.persistence.runQueued()
        }
        // a span takes at most SPAN_EVENT_LIMIT events and says so when it refuses one
        fixture.assertNoSdkErrors(if (mode == StateMode.SPANS) setOf("span_event") else emptySet())
    }

    companion object {
        const val STATES = 3
        const val REPORTED_CHANGES = 100
        const val SPAN_EVENT_LIMIT = 2_000

        /**
         * No limit that a run reaches, for the data sources of both modes.
         */
        const val LIMIT = 100_000

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1,number,#}-changes-made")
        fun parameters(): List<Array<Any>> = StateMode.entries.flatMap { mode ->
            listOf(50, 500, 1_500, 5_000).map { arrayOf<Any>(mode, it) }
        }
    }
}
