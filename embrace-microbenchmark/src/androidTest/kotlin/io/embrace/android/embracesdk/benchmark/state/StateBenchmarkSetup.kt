package io.embrace.android.embracesdk.benchmark.state

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * What the state benchmarks share: the numbers of states and of prior changes they run at, and where they write part folders.
 */
internal object StateBenchmarkSetup {

    val stateCounts: List<Int> = listOf(3, 10)

    val priorChangeCounts: List<Int> = listOf(50, 500, 1_500, 5_000)

    val versions: List<StateVersion> = StateVersion.values().toList()

    /**
     * An empty folder of its own for each benchmark class's part folders.
     */
    fun emptySessionsDir(name: String): File =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "state-benchmarks/$name").apply {
            deleteRecursively()
            mkdirs()
        }

    /**
     * How many measured changes a benchmark makes before it starts the part again, so the part holds between [priorChanges] and
     * a tenth more throughout.
     */
    fun changesBeforeRestart(priorChanges: Int): Int = maxOf(priorChanges / 10, 10)
}
