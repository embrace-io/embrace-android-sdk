package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource

/**
 * A state of the benchmarks' own, reported the way the SDK's own states are, through its data source.
 */
internal class BenchmarkStateDataSource(args: InstrumentationArgs, name: String) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { BenchmarkState(it, name) },
    defaultValue = "unknown",
    maxTransitions = CHANGE_LIMIT,
) {
    companion object {
        // above every count of changes a benchmark makes in a part, so that each measured change is listed and none refused
        const val CHANGE_LIMIT: Int = 20_000
    }
}
