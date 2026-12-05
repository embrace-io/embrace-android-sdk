package io.embrace.android.embracesdk.benchmark.state

import java.io.File

/**
 * The benchmarks of state capture, v2 beside v1, each measured as what one operation allocates on the thread that runs it, by
 * [meter]. Each figure is the median of [SAMPLES] operations, less what reading the meter itself allocates. Journals are written
 * under [dir].
 *
 * Every pass runs once to load and compile what it touches before the pass that is kept.
 */
class StateBenchmarkScenarios(
    private val meter: ThreadAllocationMeter,
    private val dir: File,
) {

    private var fixtures = 0
    private var meterOverhead = 0L

    fun run(): List<StateMeasurement> {
        measureAll()
        meterOverhead = median { }
        return measureAll()
    }

    private fun measureAll(): List<StateMeasurement> = STATE_COUNTS.flatMap { states ->
        reportingAfterChanges(states) + partChanges(states) + logs(states) + readingBack(states)
    } + logs(states = 0)

    /**
     * One report after N earlier changes: v1; v2 with the journal worker blocked; v2 with it idle on its own thread; and v2
     * with the worker inline on the reporting thread, which includes the disk write.
     */
    private fun reportingAfterChanges(states: Int): List<StateMeasurement> = CHANGES_BEFORE.flatMap { changes ->
        Variant.entries.map { variant ->
            fixture(states, variant).use { fixture ->
                val values = Array(changes + SAMPLES) { "value-$it" }
                repeat(changes) { fixture.report(it % states, values[it]) }
                val allocated = median { sample ->
                    val change = changes + sample
                    fixture.report(change % states, values[change])
                }
                measurement("report_change", variant, states, changes, allocated)
            }
        }
    }

    /** Part changes with no intervening changes, and after five changes to every state. */
    private fun partChanges(states: Int): List<StateMeasurement> = listOf(Variant.V1, Variant.V2_HELD).flatMap { variant ->
        listOf(0, CHANGES_PER_STATE).map { changesPerState ->
            fixture(states, variant).use { fixture ->
                val values = Array(SAMPLES * states * changesPerState) { "value-$it" }
                var next = 0
                val allocated = median(
                    prepare = {
                        repeat(states * changesPerState) { fixture.report(it % states, values[next++]) }
                        fixture.preparePart()
                    },
                ) {
                    fixture.changePart()
                }
                val scenario = if (changesPerState == 0) "part_change_no_change" else "part_change_after_five_changes_each"
                measurement(scenario, variant, states, null, allocated)
            }
        }
    }

    /** Log emission when the snapshot is unchanged since the previous log, and right after a state change. */
    private fun logs(states: Int): List<StateMeasurement> = listOf(Variant.V1, Variant.V2_IDLE).flatMap { variant ->
        fixture(states, variant).use { fixture ->
            val values = Array(SAMPLES) { "value-$it" }
            repeat(2) { fixture.log(MESSAGE) }
            val noChange = median { fixture.log(MESSAGE) }
            val firstAfterChange = if (states == 0) {
                null
            } else {
                median(prepare = { fixture.report(0, values[it]) }) { fixture.log(MESSAGE) }
            }
            listOfNotNull(
                measurement("log_no_change", variant, states, null, noChange),
                firstAfterChange?.let { measurement("log_first_after_change", variant, states, null, it) },
            )
        }
    }

    /** Loads a part's journal and builds its `emb-states` span. */
    private fun readingBack(states: Int): List<StateMeasurement> = fixture(states, Variant.V2_INLINE).use { fixture ->
        repeat(states * CHANGES_PER_STATE) { fixture.report(it % states, "value-$it") }
        fixture.preparePart()
        fixture.changePart()
        val journal = fixture.journals.first()
        val allocated = median { checkNotNull(fixture.readBack(journal)) }
        listOf(measurement("read_part_back", Variant.V2_INLINE, states, states * CHANGES_PER_STATE, allocated))
    }

    private fun fixture(states: Int, variant: Variant): StateBenchmarkFixture {
        val fixtureDir = File(dir, "fixture-${fixtures++}").apply {
            deleteRecursively()
            mkdirs()
        }
        return StateBenchmarkFixture(states, variant.v2, variant.workerMode, fixtureDir)
    }

    private inline fun median(prepare: (Int) -> Unit = {}, operation: (Int) -> Unit): Long {
        val counts = LongArray(SAMPLES) { sample ->
            prepare(sample)
            val before = meter.allocatedSoFar()
            operation(sample)
            meter.allocatedSoFar() - before
        }
        counts.sort()
        return counts[SAMPLES / 2]
    }

    private fun measurement(scenario: String, variant: Variant, states: Int, changes: Int?, allocated: Long) =
        StateMeasurement(scenario, variant.label, states, changes, (allocated - meterOverhead).coerceAtLeast(0), meter.unit)

    private enum class Variant(val label: String, val v2: Boolean, val workerMode: JournalWorkerMode) {
        V1("v1", false, JournalWorkerMode.HELD),
        V2_HELD("v2-worker-held", true, JournalWorkerMode.HELD),
        V2_IDLE("v2-worker-idle", true, JournalWorkerMode.IDLE),
        V2_INLINE("v2-persisting", true, JournalWorkerMode.INLINE),
    }

    private companion object {
        const val SAMPLES = 25
        const val CHANGES_PER_STATE = 5
        const val MESSAGE = "a log to stamp"
        val STATE_COUNTS = listOf(3, 10)
        val CHANGES_BEFORE = listOf(50, 500, 1_500, 5_000)
    }
}
