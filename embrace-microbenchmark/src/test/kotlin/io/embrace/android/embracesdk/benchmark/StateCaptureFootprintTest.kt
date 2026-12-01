package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.benchmark.state.AllocationMeter
import io.embrace.android.embracesdk.benchmark.state.Allocations
import io.embrace.android.embracesdk.benchmark.state.StateCaptureScenarios
import io.embrace.android.embracesdk.benchmark.state.StateMeasurement
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory

/**
 * Runs the state capture operations on the JVM and records what each allocates and writes, as a table under the module's
 * build directory. A JVM can say how many bytes a thread allocated but not how many objects, so the object counts come from
 * the same operations run on Android. Only what cannot differ from one machine to the next is asserted here.
 */
internal class StateCaptureFootprintTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun `journal record size is constant from 50 to 5000 prior changes`() {
        val results = StateCaptureScenarios(ThreadBytesMeter, tempFolder.newFolder("state-capture")).runAll()
        val table = listOf(StateMeasurement.HEADER) + results.map(StateMeasurement::toRow)
        File("build/outputs/state-capture").apply { mkdirs() }.resolve("jvm.tsv").writeText(table.joinToString("\n"))
        table.forEach(::println)

        // bytesWritten per record may differ by one byte across the four runs (varint width of the sequence)
        val records = results.filter { it.scenario == "persist-change" && it.variant == StateCaptureScenarios.RECORDER }
        StateCaptureScenarios.STATE_COUNTS.forEach { states ->
            val sizes = records.filter { it.states == states }.map { it.bytesWritten }
            assertEquals(StateCaptureScenarios.PRIOR_CHANGES.size, sizes.size)
            assertTrue("record sizes $sizes", sizes.min() > 0 && sizes.max() - sizes.min() <= 1)
        }

        // the stamp is one attribute whose text grows by one entry for each state
        assertEquals(3, StateCaptureScenarios.packedStamp(3).split(";").size)
        assertEquals(10, StateCaptureScenarios.packedStamp(10).split(";").size)

        // what each form adds to a payload, as the JSON the SDK sends
        val sizes = StateCaptureScenarios.STATE_COUNTS.flatMap { states ->
            val packed = listOf(
                Attribute("emb.app.state.packed", StateCaptureScenarios.packedStamp(states)),
                Attribute("emb.app.state.seq", "1234"),
            )
            val each = (0 until states).map { Attribute("emb.state.state-$it", "value-$it") }
            listOf(
                "log-stamp\trecorder\t$states\tpacked attribute and number\t${jsonBytes(packed)}",
                "log-stamp\tspan-per-state\t$states\tattribute for each state\t${jsonBytes(each)}",
            )
        }
        val link = jsonBytes(listOf(Attribute("emb.app.state.seq", "1234"), Attribute("emb.app.state.end_seq", "1240")))
        val rows = sizes + "span-link\trecorder\tany\ttwo numbers\t$link"
        File("build/outputs/state-capture/jvm-payload-bytes.tsv")
            .writeText((listOf("what\tvariant\tstates\tdetail\tjson_bytes") + rows).joinToString("\n"))
        rows.forEach(::println)
    }

    private fun jsonBytes(attributes: List<Attribute>): Int {
        val out = ByteArrayOutputStream()
        EmbraceSerializer().toJson(Span(attributes = attributes), Span.serializer(), out)
        val empty = ByteArrayOutputStream()
        EmbraceSerializer().toJson(Span(attributes = emptyList()), Span.serializer(), empty)
        return out.size() - empty.size()
    }

    private object ThreadBytesMeter : AllocationMeter {
        private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

        override fun measure(block: () -> Unit): Allocations {
            val thread = Thread.currentThread().id
            val before = threads.getThreadAllocatedBytes(thread)
            block()
            return Allocations(-1, threads.getThreadAllocatedBytes(thread) - before)
        }
    }
}
