package io.embrace.android.embracesdk.testframework

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType

/**
 * A state whose name, first value, limit, attributes and rule for a hosted SDK's reports a test chooses, for what
 * the SDK's built-in states cannot show.
 *
 * @param hostedRule turns a hosted SDK's text into a value, or refuses it with null. Null takes no hosted report.
 */
internal class ConfigurableStateDataSource(
    args: InstrumentationArgs,
    name: String,
    defaultValue: String,
    maxTransitions: Int,
    private val hostedRule: ((String) -> String?)? = null,
    override val changeAttributeKeys: List<String> = emptyList(),
    private val attributesOfValueLeft: (String) -> Map<String, String> = { emptyMap() },
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { value -> ConfigurableState(value, name) },
    defaultValue = defaultValue,
    maxTransitions = maxTransitions,
) {
    override val takesHostedReports: Boolean = hostedRule != null

    override fun hostedValueOf(text: String): String? = hostedRule?.invoke(text)

    override fun outgoingValueAttributes(value: String): Map<String, String> = attributesOfValueLeft(value)

    private class ConfigurableState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)
}
