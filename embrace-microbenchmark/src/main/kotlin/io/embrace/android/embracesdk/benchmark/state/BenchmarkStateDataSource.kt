package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType

/**
 * A state whose value is any text, so a benchmark can report any number of states the same way. Its limit is high enough that
 * neither version refuses a change in the counts the benchmarks make.
 */
internal class BenchmarkStateDataSource(
    args: InstrumentationArgs,
    name: String,
    initialValue: String,
    limit: Int,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { BenchmarkState(it, name) },
    defaultValue = initialValue,
    maxTransitions = limit,
) {

    private class BenchmarkState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)
}
