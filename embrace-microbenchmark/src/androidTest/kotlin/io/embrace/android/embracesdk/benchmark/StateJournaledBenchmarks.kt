package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.measureRepeated
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * What only the mode that journals state does, for the app's own OpenTelemetry exporters: a span that carries its sequence
 * numbers, a log that is handed to an exporter, and the event for each change, at 3 and 10 states.
 *
 * What the app's exporters do runs on a thread of the SDK's own, which a benchmark cannot hold, so a count of these includes
 * the work that thread does while the measured stretch is open and none of what it does after.
 */
@RunWith(Parameterized::class)
internal class StateJournaledBenchmarks(
    private val states: Int,
    private val receiving: Receiving,
) : StateBenchmarkBase() {

    /**
     * What the app has added to OpenTelemetry. [rendering] is what its receivers are shown: association is the sequence
     * numbers alone, verbose adds every state's value.
     */
    enum class Receiving(
        private val label: String,
        val rendering: String,
        val spans: Boolean,
        val logs: Boolean,
    ) {
        NOTHING("no-app-exporter", "", spans = false, logs = false),
        ASSOCIATION_SPANS("association-span-exporter", "association", spans = true, logs = false),
        VERBOSE_SPANS("verbose-span-exporter", "verbose", spans = true, logs = false),
        ASSOCIATION_LOGS("association-log-exporter", "association", spans = false, logs = true),
        VERBOSE_LOGS("verbose-log-exporter", "verbose", spans = false, logs = true),
        ;

        override fun toString(): String = label
    }

    private fun fixture(held: Boolean = true) = fixture(
        StateFixtureSettings(
            mode = StateMode.JOURNALED,
            stateCount = states,
            rendering = receiving.rendering,
            appSpanExporter = receiving.spans,
            appLogExporter = receiving.logs,
            workerHeld = held,
        ),
    ).also { it.start() }

    /**
     * A span started and ended, which carries the sequence numbers. Run with a span exporter of the app's, in each rendering.
     */
    @Test
    fun startAndEndSpan() {
        assumeTrue("a span is measured with no exporter or a span exporter", !receiving.logs)
        val fixture = fixture()
        var spans = 0
        benchmarkRule.measureRepeated {
            fixture.startSpan().stop()
            runWithMeasurementDisabled {
                fixture.drain()
                if (++spans % SPANS_PER_PART == 0) {
                    fixture.recycle()
                }
            }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * A whole log through the logger, with the stamp. Run with and without a log exporter of the app's.
     */
    @Test
    fun recordLog() {
        assumeTrue(
            "a log is measured with no exporter or a log exporter",
            receiving == Receiving.NOTHING || receiving == Receiving.ASSOCIATION_LOGS,
        )
        val fixture = fixture()
        fixture.log()
        benchmarkRule.measureRepeated {
            fixture.log()
            runWithMeasurementDisabled { fixture.discardLogs() }
        }
        fixture.assertNoSdkErrors()
    }

    /**
     * One change through to the event handed to an app log exporter: the change, the append of its record by the persistence
     * worker (an event is made only once its record is on the device) and the worker that builds events. All three run on
     * the thread that measures, which runs both workers in the measured stretch.
     */
    @Test
    fun reportChangeAndEmitEvent() {
        assumeTrue("an event is made for a log exporter", receiving.logs)
        val fixture = fixture()
        var changes = 0
        benchmarkRule.measureRepeated {
            fixture.change(0)
            fixture.workers.persistence.runQueued()
            fixture.workers.events.runQueued()
            runWithMeasurementDisabled {
                if (++changes % CHANGES_PER_PART == 0) {
                    fixture.recycle()
                }
            }
        }
        fixture.assertNoSdkErrors()
    }

    companion object {
        
        /**
         * A part's span takes a limited number of links to other spans, and each span started after the first part links to the
         * part's span, so a part is not left to take many more spans than this.
         */
        const val SPANS_PER_PART = 50
        const val CHANGES_PER_PART = 50

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}")
        fun parameters(): List<Array<Any>> = listOf(3, 10).flatMap { states ->
            Receiving.entries.map { arrayOf<Any>(states, it) }
        }
    }
}
