package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.spans.EmbraceSpan
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * What it costs to start and end one span, which takes its link to state, against no state recorded, 3 states and 10 states, and
 * against a build with state capture off, which is the same span with no link at all.
 *
 * Time means something only on a real device. Allocation counts mean the same on an emulator.
 */
@RunWith(Parameterized::class)
class AppStateSpanBenchmarks(private val variant: Variant) {

    enum class Variant(val states: Int?) {
        CAPTURE_OFF(null),
        NO_STATE(0),
        STATES_3(3),
        STATES_10(10),
    }

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: TelemetryDestinationHarness

    @Before
    fun setUp() {
        val clock = FakeClock()
        val states = variant.states
        val recorder = states?.let {
            StateRecorder(clock).also { recorder -> DeclaredStates(recorder, clock, it).setInitialValues() }
        }
        harness = TelemetryDestinationHarness(useKotlinSdk = true, clock = clock, stateSource = recorder)
    }

    @Test
    fun startAndEndOneSpan() {
        checkLink()
        var count = 0
        benchmarkRule.measureRepeated {
            val span = checkNotNull(harness.spanService.createSpan(name = "state-benchmark-span") as EmbraceSpan)
            span.start()
            span.stop()
            if (++count % CLEANUP_PERIOD == 0) {
                runWithMeasurementDisabled { cleanup() }
            }
        }
    }

    /**
     * Makes sure that a span is linked in the variants that link it, and not in the others.
     */
    private fun checkLink() {
        val span = checkNotNull(harness.spanService.createSpan(name = "state-benchmark-link-check") as EmbraceSpan)
        span.start()
        span.stop()
        val completed = harness.spanRepository.completedOtelSpans().single()
        val linked = completed.attributes.orEmpty().any { it.key == StateNames.SEQ }
        assertEquals("a span is linked to state", (variant.states ?: 0) > 0, linked)
        cleanup()
    }

    private fun cleanup() {
        harness.spanRepository.flushOtelSpans()
        harness.currentSessionPartSpan.endSession(true)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = Variant.entries.map { arrayOf(it) }

        private const val CLEANUP_PERIOD = 64
    }
}
