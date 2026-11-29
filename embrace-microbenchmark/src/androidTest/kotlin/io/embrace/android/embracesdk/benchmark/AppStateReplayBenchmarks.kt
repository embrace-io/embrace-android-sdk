package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * What it costs to report a change when an app's log exporter is to be given an event for it, with 3 and with 10 states.
 *
 * The first benchmark leaves the event queued for the replay's worker, which is held, as it is for as long as the journal has not
 * written the change. The second has the replay's event built and emitted on the reporting thread, with the journal appending at
 * once, so that its figure includes the work the replay's own worker does, and the hand-over of the event to the app's exporter.
 * Time means something only on a real device. Allocation counts mean the same on an emulator.
 */
@RunWith(Parameterized::class)
class AppStateReplayBenchmarks(private val states: Int) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private var fixture: RecordingFixture? = null

    @After
    fun tearDown() {
        fixture?.close()
    }

    @Test
    fun reportChangeWithTheReplayQueued() {
        val queued = RecordingFixture(states, RecordingFixture.Mode.REPLAY_QUEUED).also { fixture = it }
        queued.startPart(0)
        queued.settle()
        var count = 0
        benchmarkRule.measureRepeated {
            queued.report()
            // the replay queue is bounded, so queued events are flushed regularly
            if (++count % REFRESH == 0) {
                runWithMeasurementDisabled {
                    queued.startPart(0)
                    queued.settle()
                }
            }
        }
    }

    @Test
    fun reportChangeWithTheReplayEventBuiltAndEmitted() {
        val emitted = RecordingFixture(states, RecordingFixture.Mode.REPLAY_EMITTED).also { fixture = it }
        emitted.startPart(0)
        benchmarkRule.measureRepeated {
            emitted.report()
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun parameters(): List<Array<Any>> = listOf(arrayOf(3), arrayOf(10))

        private const val REFRESH = 256
    }
}
