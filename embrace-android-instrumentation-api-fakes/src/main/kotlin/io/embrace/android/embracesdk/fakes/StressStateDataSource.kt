package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.datasource.DataSource
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceFactory
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

/**
 * A state that exists only in tests of the second version of state capture: its limit is above the limit across every
 * state, it declares attribute keys of its own, it takes reports from a hosted SDK, and it refuses hosted text that starts
 * with "invalid".
 */
class StressStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = ::StressState,
    defaultValue = "idle",
    maxTransitions = LIMIT,
) {
    override val declaredAttributeKeys: List<String> = listOf("stress.detail", "emb.app.state.sneaky")

    override val acceptsHostedReports: Boolean = true

    override fun valueFromHostedText(text: String): String? = text.takeUnless { it.startsWith("invalid") }

    companion object {
        const val LIMIT: Int = 20_000
    }
}

class StressState(initialValue: String) : State<String>(initialValue, "stress")

/**
 * Registers [StressStateDataSource] only in a process where the second version of state capture runs.
 */
class StressInstrumentationProvider : InstrumentationProvider {
    override fun register(args: InstrumentationArgs): DataSourceFactory<DataSource>? =
        if (args.stateV2 != null) {
            { StressStateDataSource(args) }
        } else {
            null
        }
}
