package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue

/**
 * State data source that accepts any value, including [TestStateValue].
 */
class TestStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<Any>(
    args = args,
    stateTypeFactory = ::TestState,
    defaultValue = "UNKNOWN",
    changeAttributeKeys = TEST_STATE_ATTRIBUTE_KEYS,
) {
    override val acceptsHostedReports: Boolean = true

    override fun hostedValue(text: String): Any? = text.takeUnless { it == UNPARSEABLE_HOSTED_TEXT }
}

/**
 * The attribute keys the test state declares for its changes. One uses the prefix reserved for state, which makes it invalid,
 * and one is a key the SDK itself puts on every log record.
 */
val TEST_STATE_ATTRIBUTE_KEYS: List<String> = listOf("test.kept", "emb.app.state.seq", "test.also-kept", "log.record.uid")

/**
 * A hosted report with this text is one the test state cannot turn into a value.
 */
const val UNPARSEABLE_HOSTED_TEXT: String = "unparseable"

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
)

class UnboundedTestState(initialValue: Any) : State<Any>(initialValue, "test-unbounded")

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
