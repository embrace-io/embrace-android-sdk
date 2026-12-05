package io.embrace.android.embracesdk.benchmark.state

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM run of the state benchmarks measuring per-thread allocated bytes per operation; results go to the build folder. Device object
 * counts come from the instrumented benchmarks.
 */
internal class StateAllocationJvmTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun `every benchmark of state capture gives a figure`() {
        val measurements = StateBenchmarkScenarios(JvmThreadAllocationMeter, tempFolder.newFolder("journals")).run()
        File("build/state-benchmarks").apply { mkdirs() }.resolve("jvm-allocated-bytes.txt")
            .writeText(measurements.joinToString("\n", postfix = "\n"))
        assertTrue(measurements.isNotEmpty())
        assertTrue(measurements.all { it.allocated >= 0 })
    }
}
