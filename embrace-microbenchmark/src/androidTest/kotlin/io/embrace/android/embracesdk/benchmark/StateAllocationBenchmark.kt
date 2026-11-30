package io.embrace.android.embracesdk.benchmark

import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * Counts what capturing app state allocates on the real Android runtime, for the older state model, which keeps a span for each
 * state, and for the newer one, which keeps one journal for all of them, at two numbers of states.
 *
 * Each figure is the number of objects, and of bytes, allocated across every thread of the process while one operation runs,
 * read from the runtime's own counters. Each operation is run a few times after an identical warm up and the lowest figure is
 * kept, since anything another thread allocates meanwhile can only add to a figure. No time is measured.
 */
@Suppress("DEPRECATION")
@RunWith(Parameterized::class)
class StateAllocationBenchmark(private val stateCount: Int, private val newerModel: Boolean) {

    private lateinit var sessionsDir: File
    private val harnesses = ArrayList<StateBenchmarkHarness>()

    @Before
    fun setUp() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        sessionsDir = File(cacheDir, "state-benchmark-${System.nanoTime()}").apply { mkdirs() }
        Debug.startAllocCounting()
    }

    @After
    fun tearDown() {
        Debug.stopAllocCounting()
        harnesses.forEach(StateBenchmarkHarness::close)
        sessionsDir.deleteRecursively()
    }

    @Test
    fun reportAChangeAfterEarlierChanges() {
        warmUp { it.reportChange() }
        EARLIER_CHANGES.forEach { earlier ->
            val harness = harness(JournalWorker.HELD)
            repeat(earlier) { harness.reportChange() }
            report("report_change_after_$earlier", measure { harness.reportChange() })
        }
    }

    @Test
    fun persistAChangeAfterEarlierChanges() {
        EARLIER_CHANGES.forEach { earlier ->
            val harness = harness(JournalWorker.HELD)
            if (newerModel) {
                // the newer model appends one entry for a change, whatever the file already holds
                val writer = harness.journalWriter(harness.newPartDirectory())
                var ordinal = 0
                writer.write(ordinal++, StateJournalRecord.Opening(0, harness.clock.now(), emptyList(), emptyList()))
                val entries = Array(earlier + WARM_UP_OPS + WINDOWS * OPS) { changeEntry(it) }
                repeat(earlier + WARM_UP_OPS) { writer.write(ordinal, entries[ordinal++ - 1]) }
                report("persist_change_after_$earlier", measure { writer.write(ordinal, entries[ordinal++ - 1]) })
                writer.close()
            } else {
                // the older model writes every state's span again, with every change each one holds
                val target = harness.writeTarget(harness.newPartDirectory())
                repeat(earlier) { harness.reportChange() }
                repeat(WARM_UP_OPS / 10) { harness.persistOlderModel(target) }
                report("persist_change_after_$earlier", measure { harness.persistOlderModel(target) })
            }
        }
    }

    @Test
    fun changeThePartWithNoStateChanged() {
        warmUp(JournalWorker.INLINE, WARM_UP_OPS / 10) { it.changePart() }
        val harness = harness(JournalWorker.INLINE)
        report("part_change_no_state_changed", measure { harness.changePart() })
    }

    @Test
    fun changeThePartAfterEveryStateChangedFiveTimes() {
        warmUp(JournalWorker.INLINE, WARM_UP_OPS / 10) {
            repeat(CHANGES_PER_STATE * stateCount) { _ -> it.reportChange() }
            it.changePart()
        }
        val harness = harness(JournalWorker.INLINE)
        report(
            "part_change_after_each_state_changed_5_times",
            measure(before = { repeat(CHANGES_PER_STATE * stateCount) { harness.reportChange() } }) { harness.changePart() },
        )
    }

    @Test
    fun reportAChangeWithTheWorkerHeld() {
        // the older model has no worker between a report and its span, so there is nothing to measure beside this
        assumeTrue(newerModel)
        warmUp { it.reportChange() }
        val harness = harness(JournalWorker.HELD)
        report("report_change_worker_held", measure { harness.reportChange() })
    }

    @Test
    fun reportAChangeWithTheWorkerFree() {
        assumeTrue(newerModel)
        warmUp(JournalWorker.FREE) {
            it.reportChange()
            it.awaitJournal()
        }
        val harness = harness(JournalWorker.FREE)
        report(
            "report_change_worker_free",
            measure {
                harness.reportChange()
                harness.awaitJournal()
            },
        )
    }

    @Test
    fun stampALogWithNoChangeSinceTheLast() {
        warmUp {
            it.log()
            it.flushLogs()
        }
        val harness = harness(JournalWorker.HELD)
        repeat(stateCount) { harness.reportChange() }
        harness.log()
        report("log_no_change_since_last", measure(before = harness::flushLogs) { harness.log() })
    }

    @Test
    fun stampTheFirstLogAfterAChange() {
        warmUp {
            it.reportChange()
            it.log()
            it.flushLogs()
        }
        val harness = harness(JournalWorker.HELD)
        report(
            "log_first_after_change",
            measure(
                before = {
                    harness.flushLogs()
                    harness.reportChange()
                },
            ) { harness.log() },
        )
    }

    @Test
    fun readAPartBackForDelivery() {
        listOf(CHANGES_PER_STATE, CHANGES_PER_STATE_IN_A_BUSY_PART).forEach { changesPerState ->
            val harness = harness(JournalWorker.INLINE)
            repeat(changesPerState * stateCount) { harness.reportChange() }
            val directory = harness.writePartForDelivery(SESSION_SPAN)
            repeat(WARM_UP_OPS / 10) { harness.readForDelivery(directory) }
            report("read_part_back_${changesPerState}_changes_per_state", measure { harness.readForDelivery(directory) })
        }
    }

    private fun harness(worker: JournalWorker): StateBenchmarkHarness =
        StateBenchmarkHarness(stateCount, newerModel, File(sessionsDir, "h${harnesses.size}").apply { mkdirs() }, worker)
            .also(harnesses::add)

    /**
     * Runs [operation] often enough, on a harness that is then thrown away, that everything measured afterwards runs as
     * compiled code and against classes that are already loaded.
     */
    private inline fun warmUp(
        worker: JournalWorker = JournalWorker.HELD,
        times: Int = WARM_UP_OPS,
        operation: (StateBenchmarkHarness) -> Unit,
    ) {
        val harness = harness(worker)
        repeat(times) { operation(harness) }
    }

    private fun changeEntry(index: Int) = StateJournalRecord.Change(
        sequence = index + 1L,
        timeMs = 1_700_000_000_000L + index,
        name = "bench-state-${index % stateCount}",
        value = StateValue("screen-number-${index % 64}"),
        attributes = emptyMap(),
    )

    /**
     * Counts what [operation] allocates, leaving out whatever [before] does ahead of each run of it.
     */
    private inline fun measure(before: () -> Unit = {}, operation: () -> Unit): Allocations {
        var fewestObjects = Long.MAX_VALUE
        var fewestBytes = Long.MAX_VALUE
        repeat(WINDOWS) {
            var objects = 0L
            var bytes = 0L
            repeat(OPS) {
                before()
                val objectsBefore = Debug.getGlobalAllocCount()
                val bytesBefore = Debug.getGlobalAllocSize()
                operation()
                objects += Debug.getGlobalAllocCount() - objectsBefore
                bytes += Debug.getGlobalAllocSize() - bytesBefore
            }
            fewestObjects = minOf(fewestObjects, objects)
            fewestBytes = minOf(fewestBytes, bytes)
        }
        return Allocations(fewestObjects.toDouble() / OPS, fewestBytes.toDouble() / OPS)
    }

    private fun report(label: String, allocations: Allocations) {
        val model = if (newerModel) "newer" else "older"
        val key = "${label}_${stateCount}_states_$model"
        Log.i(TAG, "RESULT $key objects=${allocations.objects} bytes=${allocations.bytes}")
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply {
                putDouble("${key}_objects_allocated", allocations.objects)
                putDouble("${key}_bytes_allocated", allocations.bytes)
            },
        )
    }

    private class Allocations(val objects: Double, val bytes: Double)

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} states, newer model {1}")
        fun parameters(): List<Array<Any>> = listOf(3, 10).flatMap { states -> listOf(arrayOf(states, false), arrayOf(states, true)) }

        private const val TAG = "StateAllocationBenchmark"
        private val EARLIER_CHANGES = listOf(50, 500, 1_500, 5_000)
        private const val WARM_UP_OPS = 3_000
        private const val WINDOWS = 5
        private const val OPS = 20
        private const val CHANGES_PER_STATE = 5
        private const val CHANGES_PER_STATE_IN_A_BUSY_PART = 100

        private val SESSION_SPAN = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            parentSpanId = "0000000000000000",
            name = "emb-session",
            startTimeNanos = 1_700_000_000_000_000_000L,
            endTimeNanos = 1_700_000_030_000_000_000L,
            status = Span.Status.UNSET,
            events = emptyList(),
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "cc2cf88e06f8fdc6"),
                Attribute("emb.session_part_id", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
                Attribute("emb.user_session_id", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            ),
            links = emptyList(),
        )
    }
}
