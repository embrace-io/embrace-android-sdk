package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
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
        reportingAfterChanges(states) + partChanges(states) + logs(states) + readingBack(states) + readingBackV1(states) +
            spanLinks(states)
    } + logs(states = 0)

    /**
     * One report after N earlier changes: v1; v1 with the append of its state span to the part's span snapshots, which is how v1
     * persists a change; v2 with the journal worker blocked; v2 with it idle on its own thread; and v2 with the worker inline on
     * the reporting thread, which includes the disk write.
     */
    private fun reportingAfterChanges(states: Int): List<StateMeasurement> = CHANGES_BEFORE.flatMap { changes ->
        Variant.entries.map { variant ->
            fixture(states, variant).use { fixture ->
                val values = Array(changes + SAMPLES) { "value-$it" }
                repeat(changes) { fixture.report(it % states, values[it]) }
                if (variant.persistsV1) {
                    fixture.findV1StateSpans()
                    // the first append rolls the snapshots file up; later ones append to it
                    fixture.persistV1Change(0)
                }
                val allocated = median { sample ->
                    val change = changes + sample
                    fixture.report(change % states, values[change])
                    if (variant.persistsV1) {
                        fixture.persistV1Change(change % states)
                    }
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

    /**
     * v1's counterpart: reading back the part's files with the state spans that ended with the part, less reading back the same
     * part with none, so that the figure is what v1's state adds to reading a part back.
     */
    private fun readingBackV1(states: Int): List<StateMeasurement> = fixture(states, Variant.V1).use { fixture ->
        repeat(states * CHANGES_PER_STATE) { fixture.report(it % states, "value-$it") }
        fixture.changePart()
        val withStates = fixture.writeEndedV1Part(withStates = true)
        val withoutStates = fixture.writeEndedV1Part(withStates = false)
        val allocated = median { checkNotNull(fixture.readBackV1(withStates)) } -
            median { checkNotNull(fixture.readBackV1(withoutStates)) }
        listOf(
            StateMeasurement(
                scenario = "read_part_back",
                variant = Variant.V1.label,
                states = states,
                changesBefore = states * CHANGES_PER_STATE,
                allocated = allocated.coerceAtLeast(0),
                unit = meter.unit,
            ),
        )
    }

    /** A span of the app's started, and one ended after a change: v2 links each to state, and v1 adds nothing to either. */
    private fun spanLinks(states: Int): List<StateMeasurement> = listOf(Variant.V1, Variant.V2_IDLE).flatMap { variant ->
        fixture(states, variant).use { fixture ->
            val values = Array(SAMPLES) { "value-$it" }
            repeat(states) { fixture.report(it, "first-$it") }
            var span: EmbraceSdkSpan? = null
            val start = median(prepare = { span?.stop(errorCode = null, endTimeMs = null) }) { span = fixture.startSpan() }
            // a figure for v2 measures the link only where the span carries it
            check(fixture.carriesStateLink(checkNotNull(span)) == variant.v2)
            span?.stop(errorCode = null, endTimeMs = null)
            val endAfterChange = median(
                prepare = {
                    span = fixture.startSpan()
                    fixture.report(0, values[it])
                },
            ) {
                checkNotNull(span).stop(errorCode = null, endTimeMs = null)
            }
            listOf(
                measurement("span_start", variant, states, null, start),
                measurement("span_end_after_change", variant, states, null, endAfterChange),
            )
        }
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

    private enum class Variant(val label: String, val v2: Boolean, val workerMode: JournalWorkerMode, val persistsV1: Boolean) {
        V1("v1", false, JournalWorkerMode.HELD, false),
        V1_PERSISTING("v1-persisting", false, JournalWorkerMode.HELD, true),
        V2_HELD("v2-worker-held", true, JournalWorkerMode.HELD, false),
        V2_IDLE("v2-worker-idle", true, JournalWorkerMode.IDLE, false),
        V2_INLINE("v2-persisting", true, JournalWorkerMode.INLINE, false),
    }

    private companion object {
        const val SAMPLES = 25
        const val CHANGES_PER_STATE = 5
        const val MESSAGE = "a log to stamp"
        val STATE_COUNTS = listOf(3, 10)
        val CHANGES_BEFORE = listOf(50, 500, 1_500, 5_000)
    }
}
