package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import java.io.File

/**
 * What every benchmark of state capture shares: the rule, and a fixture for each benchmark that is removed with its files
 * when the benchmark is over.
 *
 * What a benchmark counts is only what it does inside `measureRepeated`'s measured stretch. Everything that sets the next
 * iteration up is done in `runWithMeasurementDisabled`: the work that the held persistence worker was handed is run there,
 * and a new session part is started there where the limits on a part would otherwise be reached.
 */
internal abstract class StateBenchmarkBase {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private val made = mutableListOf<Pair<StateCaptureFixture, File>>()

    protected fun fixture(settings: StateFixtureSettings): StateCaptureFixture {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val folder = File(cache, "state-benchmarks/${System.nanoTime()}").apply { mkdirs() }
        return StateCaptureFixture(settings, folder).also { made.add(it to folder) }
    }

    protected fun journaledOrSpans(mode: StateMode, states: Int, limit: Int = StateFixtureSettings.DEFAULT_CHANGE_LIMIT) =
        StateFixtureSettings(mode = mode, stateCount = states, changeLimit = limit)

    /**
     * Fails the benchmark if the SDK reported an error while it ran, or applied a limit that is not in [expectedLimits], since a
     * count taken from such a run means nothing: a change that a limit refuses takes a shorter path than one that is taken.
     */
    protected fun StateCaptureFixture.assertNoSdkErrors(expectedLimits: Set<String> = emptySet()) {
        assertEquals("SDK errors: ${errors.describe()}", 0, errors.errors.size)
        assertEquals("limits applied during the run", emptyMap<String, Int>(), unexpectedLimits(expectedLimits))
    }

    @After
    fun removeFixtures() {
        made.forEach { (fixture, folder) ->
            fixture.close()
            folder.deleteRecursively()
        }
        made.clear()
    }
}

/**
 * The (mode, number of states) pairs a benchmark runs at. `0` is the floor: nothing declared, and in the mode that makes a
 * span for each state, no journal either. A run can be limited to some of the state counts with the instrumentation argument
 * `stateBenchmarkStates` (a list such as `3,10`), which the emulator run uses to take the rows that matter most first.
 */
internal fun statePoints(counts: List<Int> = listOf(0, 1, 3, 10)): List<Array<Any>> {
    val only = InstrumentationRegistry.getArguments().getString(STATES_ARGUMENT)
        ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toSet()
    return counts.filter { only == null || it in only }.flatMap { states ->
        StateMode.entries.map { mode -> arrayOf<Any>(mode, states) }
    }
}

private const val STATES_ARGUMENT = "stateBenchmarkStates"
