package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue

/**
 * State data source that accepts any value, including [TestStateValue]. Where it reports to the state recorder it takes hosted
 * reports, and refuses the one text [REFUSED_HOSTED_TEXT], since none of the SDK's own data sources refuse a text.
 */
class TestStateDataSource(
    args: InstrumentationArgs,
    defaultValue: Any = "UNKNOWN",
    limit: Int = 100,
    keys: List<String> = emptyList(),
    hostedValue: ((String) -> Any?)? = { text -> text.takeUnless { it == REFUSED_HOSTED_TEXT } },
) : StateDataSource<Any>(
    args = args,
    stateTypeFactory = ::TestState,
    defaultValue = defaultValue,
    maxTransitions = limit,
    stateKeys = keys,
    hostedValue = hostedValue,
) {
    companion object {
        const val REFUSED_HOSTED_TEXT: String = "refused-by-test-state"
    }
}

class TestState(initialValue: Any) : State<Any>(initialValue, "test")

/**
 * A state value whose string form alone does not identify it: a [SystemValue] and a [NonSystemValue] can share the same [value].
 */
sealed class TestStateValue {
    abstract val value: String

    override fun toString(): String = value

    data class NonSystemValue(override val value: String) : TestStateValue()

    data class SystemValue(override val value: String) : TestStateValue(), SystemStateValue
}
