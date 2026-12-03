package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateInstrumentationProvider
import io.embrace.android.embracesdk.internal.config.isStateCaptureV2Active

/**
 * Registers [WideLimitStateDataSource] only where states are recorded through the state recorder, so that tests of
 * states recorded as spans keep the states they have always had.
 */
class WideLimitInstrumentationProvider : StateInstrumentationProvider<WideLimitStateDataSource, String>(
    configGate = { configService.isStateCaptureV2Active() },
) {
    override fun factoryProvider(args: InstrumentationArgs): () -> WideLimitStateDataSource = {
        WideLimitStateDataSource(args)
    }
}
