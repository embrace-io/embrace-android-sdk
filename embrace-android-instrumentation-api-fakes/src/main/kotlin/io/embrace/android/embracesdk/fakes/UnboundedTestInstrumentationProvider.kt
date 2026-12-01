package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateInstrumentationProvider

class UnboundedTestInstrumentationProvider : StateInstrumentationProvider<UnboundedTestStateDataSource, Any>(
    configGate = { configService.stateRecorderEnabled },
) {
    override fun factoryProvider(args: InstrumentationArgs): () -> UnboundedTestStateDataSource {
        return {
            UnboundedTestStateDataSource(args)
        }
    }
}
