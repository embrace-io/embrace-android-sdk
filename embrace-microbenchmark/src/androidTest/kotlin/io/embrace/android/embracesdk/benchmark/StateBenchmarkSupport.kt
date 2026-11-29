package io.embrace.android.embracesdk.benchmark

import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * How many iterations may run before a benchmark starts its recording over, so that the history each iteration finds stays
 * within 2% of the history the benchmark names (and is the named history, to the iteration, when that is small).
 */
internal fun iterationsPerRebuild(history: Int): Int = maxOf(1, history / 50)

internal fun scratchDir(label: String): File =
    File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "state-bench-$label-${System.nanoTime()}")

/**
 * Starts a recording over once enough iterations have run on it.
 */
internal class Rebuilds(private val every: Int, private val rebuild: () -> Unit) {
    private var sinceRebuild = 0

    init {
        rebuild()
    }

    fun ifDue() {
        if (++sinceRebuild >= every) {
            sinceRebuild = 0
            rebuild()
        }
    }
}

/**
 * Reports a figure a benchmark checked about its own run, so that the output shows it measured what it says it did.
 */
internal fun reportCheck(tag: String, key: String, value: Long) {
    Log.i(tag, "$key=$value")
    InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putLong(key, value) })
}
