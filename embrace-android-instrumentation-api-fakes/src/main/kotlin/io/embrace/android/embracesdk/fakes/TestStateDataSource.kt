package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue

/**
 * State data source that accepts any value, including [TestStateValue].
 *
 * It takes a hosted SDK's text as its value unless the text starts with [REFUSED_HOSTED_PREFIX], and a change of it may
 * carry [ATTRIBUTE_ONE] and [ATTRIBUTE_TWO]. What it says of the value being left is whatever [leavingAttributes] holds.
 */
class TestStateDataSource(
    args: InstrumentationArgs,
    defaultValue: Any = "UNKNOWN",
    maxTransitions: Int = 100,
    stateName: String = "test",
) : StateDataSource<Any>(
    args = args,
    stateTypeFactory = { TestState(it, stateName) },
    defaultValue = defaultValue,
    maxTransitions = maxTransitions,
    attributeKeys = listOf(ATTRIBUTE_ONE, ATTRIBUTE_TWO),
) {
    @Volatile
    var leavingAttributes: Map<String, String> = emptyMap()

    /** How many times the attributes of a value being left were gathered. */
    @Volatile
    var gatherCount: Int = 0

    override val takesHostedReports: Boolean = true

    override fun hostedValue(text: String): Any? = text.takeUnless { it.startsWith(REFUSED_HOSTED_PREFIX) }

    override fun outgoingValueAttributes(value: Any): Map<String, String> {
        gatherCount++
        return leavingAttributes
    }

    companion object {
        const val ATTRIBUTE_ONE: String = "test.one"
        const val ATTRIBUTE_TWO: String = "test.two"
        const val REFUSED_HOSTED_PREFIX: String = "!"
    }
}

class TestState(initialValue: Any, stateName: String = "test") : State<Any>(initialValue, stateName)

/**
 * A state value whose string form alone does not identify it: a [SystemValue] and a [NonSystemValue] can share the same [value].
 */
sealed class TestStateValue {
    abstract val value: String

    override fun toString(): String = value

    data class NonSystemValue(override val value: String) : TestStateValue()

    data class SystemValue(override val value: String) : TestStateValue(), SystemStateValue
}
