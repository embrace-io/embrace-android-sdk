package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination

/**
 * What a state's data source is handed: the real destination for its telemetry, and stand-ins for the rest of the SDK,
 * none of which a state uses.
 */
internal class StateBenchmarkArgs(
    base: FakeInstrumentationArgs,
    override val destination: TelemetryDestination,
) : InstrumentationArgs by base
