package io.embrace.android.embracesdk.benchmark.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Measures, on the JVM, the bytes that capturing states writes and allocates, both ways of capturing them, and writes
 * the figures to a file. What it asserts is only what holds whatever the machine: how what is written grows.
 */
internal class StateCaptureCostTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var scenarios: StateBenchmarkScenarios

    @Before
    fun setUp() {
        scenarios = StateBenchmarkScenarios(JvmAllocationMeter(), tempFolder.newFolder("state-benchmarks"))
    }

    @Test
    fun `all scenarios run at both state counts and are written to the report`() {
        val measurements = scenarios.runAll()
        val report = File(REPORT_PATH).apply { parentFile?.mkdirs() }
        report.writeText(
            measurements.joinToString(separator = "\n", prefix = HEADER + "\n") {
                listOf(
                    it.scenario,
                    it.mode,
                    it.stateCount,
                    it.objectsPerOperation,
                    it.bytesAllocatedPerOperation,
                    it.bytesWrittenPerOperation,
                ).joinToString(",")
            },
        )
        assertEquals(EXPECTED_ROWS, measurements.size)
    }

    @Test
    fun `journal record size is independent of history apart from varint growth`() {
        val first = scenarios.persistChange(StateCaptureMode.RECORDER, StateBenchmarkScenarios.SDK_STATE_COUNT, 50)
        val last = scenarios.persistChange(StateCaptureMode.RECORDER, StateBenchmarkScenarios.SDK_STATE_COUNT, 5_000)

        val growth = last.bytesWrittenPerOperation - first.bytesWrittenPerOperation
        assertTrue("grew by $growth bytes a record", growth in 0.0..MAX_NUMBER_WIDTH_GROWTH)
    }

    @Test
    fun `stored log state attributes stay compact as states are added`() {
        val few = scenarios.log(StateCaptureMode.RECORDER, StateBenchmarkScenarios.SDK_STATE_COUNT, afterChange = false)
        val more = scenarios.log(StateCaptureMode.RECORDER, StateBenchmarkScenarios.MORE_STATES_COUNT, afterChange = false)

        // the packed text holds one more name and value for each state, and nothing else is added
        assertTrue(more.bytesWrittenPerOperation > few.bytesWrittenPerOperation)
        assertTrue(more.bytesWrittenPerOperation < few.bytesWrittenPerOperation * MORE_STATES_FACTOR)
    }

    private companion object {
        const val REPORT_PATH = "build/reports/state-capture/jvm-measurements.csv"
        const val HEADER = "scenario,mode,states,objects_per_op,bytes_allocated_per_op,bytes_written_per_op"

        // thirteen figures in each of the two modes and the two that only the recorder has, at two numbers of states
        const val EXPECTED_ROWS = 56
        const val MAX_NUMBER_WIDTH_GROWTH = 4.0
        const val MORE_STATES_FACTOR = 4.0
    }
}
