package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

/**
 * A state with a per-state change limit higher than the global limit, which no built-in state has.
 * Tests need it to reach the global limit.
 */
class WideLimitStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = ::WideLimitState,
    defaultValue = "start",
    maxTransitions = MAX_TRANSITIONS,
    attributeKeys = ATTRIBUTE_KEYS,
) {
    companion object {
        const val STATE_NAME: String = "test-wide"
        const val MAX_TRANSITIONS: Int = 20_000

        /** More keys than a declaration may keep, so a test can observe the cap. */
        val ATTRIBUTE_KEYS: List<String> = List(9) { "wide.key${it + 1}" }
    }
}

class WideLimitState(initialValue: String) : State<String>(initialValue, WideLimitStateDataSource.STATE_NAME)
