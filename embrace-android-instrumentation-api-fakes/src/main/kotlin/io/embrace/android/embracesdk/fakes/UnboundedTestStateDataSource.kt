package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

/**
 * A state that allows more changes in a session part than any limit across states, registered only where state goes through
 * the ordered recorder.
 */
class UnboundedTestStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<Any>(
    args = args,
    stateTypeFactory = ::UnboundedTestState,
    defaultValue = "UNKNOWN",
    maxTransitions = 20_000,
) {
    private class UnboundedTestState(initialValue: Any) : State<Any>(initialValue, "test-unbounded")
}
