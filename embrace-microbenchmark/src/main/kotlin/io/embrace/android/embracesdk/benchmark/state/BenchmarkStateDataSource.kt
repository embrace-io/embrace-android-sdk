package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

/**
 * A state with nothing of its own but a name, whose limit on changes is wide enough that a benchmark is measuring a
 * change that is recorded and not one that a limit refused.
 */
internal class BenchmarkStateDataSource(
    args: InstrumentationArgs,
    name: String,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { BenchmarkState(it, name) },
    defaultValue = FIRST_VALUE,
    maxTransitions = MAX_TRANSITIONS,
) {
    private class BenchmarkState(initialValue: String, name: String) : State<String>(initialValue, name)

    companion object {
        const val FIRST_VALUE: String = "value-0"
        const val MAX_TRANSITIONS: Int = 20_000
    }
}
