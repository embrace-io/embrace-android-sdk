package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Bytes the reporting thread allocates for one change after many changes, on the JVM, with the journal's worker held so only
 * the reporting thread's own cost is counted.
 */
internal class StateReportAllocationTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val threadBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun bytesPerReport(previous: Int, states: Int): Double {
        val latch = CountDownLatch(1)
        val executor = Executors.newSingleThreadScheduledExecutor()
        executor.submit { latch.await() }
        val clock = FakeClock(1_000)
        val recorder = StateRecorder(clock, StateCounter { }, globalLimit = Int.MAX_VALUE)
        val declarations = (0 until states).map { StateDeclaration("state-$it", Int.MAX_VALUE, emptyList()) }
        declarations.forEach(recorder::onDeclaration)
        val flips = IntArray(states)
        fun change(i: Int) {
            val flip = ++flips[i]
            recorder.onUpdate(StateUpdate(declarations[i], StateValue.of(if (flip % 2 == 0) "wifi" else "none"), clock.now()))
        }
        declarations.indices.forEach(::change)
        val file = File(tempFolder.root, "journal-$previous-$states")
        recorder.beginJournal(JournalWriter({ file }, BackgroundWorker(executor), { }, FakeErrorHandler()), clock.now())
        repeat(previous) { change(it % states) }
        repeat(WARMUP) { change(0) }
        val before = threadBean.getThreadAllocatedBytes(Thread.currentThread().id)
        repeat(MEASURED) { change(0) }
        val after = threadBean.getThreadAllocatedBytes(Thread.currentThread().id)
        latch.countDown()
        executor.shutdownNow()
        return (after - before).toDouble() / MEASURED
    }

    @Test
    fun `reporting a change allocates the same however many came before it`() {
        val rows = listOf(3, 10).flatMap { states ->
            listOf(50, 500, 1500, 5000).map { n -> Triple(states, n, bytesPerReport(n, states)) }
        }
        rows.forEach { (states, n, bytes) -> println("report after $n changes, $states states: ${"%.1f".format(bytes)} bytes") }
        val dir = File("build/reports/state-capture").apply { mkdirs() }
        File(dir, "report-allocation-jvm.tsv").writeText(
            (listOf("states\tchanges before\tbytes allocated per report (JVM)") + rows.map { "${it.first}\t${it.second}\t${"%.1f".format(it.third)}" })
                .joinToString("\n"),
        )
        // the JIT sometimes removes an allocation in one run, which only lowers a figure, so the largest of the shorter
        // histories is the bound
        listOf(3, 10).forEach { states ->
            val shorter = rows.filter { it.first == states && it.second < 5000 }.maxOf { it.third }
            val at5000 = rows.single { it.first == states && it.second == 5000 }.third
            assertTrue("after 5000: $at5000, at most $shorter before", at5000 <= shorter * 1.05)
        }
    }

    private companion object {
        const val WARMUP = 20_000
        const val MEASURED = 50_000
    }
}
