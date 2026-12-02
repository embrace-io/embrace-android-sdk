package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource

/**
 * State data source whose default value is an empty string. No provider registers it, since every session would then count
 * its default: a test that wants it adds it to the running SDK itself.
 */
class EmptyDefaultStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = ::EmptyDefaultState,
    defaultValue = "",
) {
    override val acceptsHostedReports: Boolean = true

    override fun hostedValue(text: String): String = text
}
