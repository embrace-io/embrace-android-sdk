package io.embrace.android.embracesdk.internal.instrumentation.powersave

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateInstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.worker.Worker

class PowerStateInstrumentationProvider :
    StateInstrumentationProvider<PowerStateDataSource, SchemaType.PowerState.PowerMode>(
        configGate = { configService.config.autoDataCapture.powerSaveModeCaptureEnabled },
    ) {

    override val asyncInit: Boolean = true

    override fun factoryProvider(args: InstrumentationArgs): () -> PowerStateDataSource {
        return {
            PowerStateDataSource(
                args = args,
                backgroundWorker = args.backgroundWorker(Worker.Background.NonIoRegWorker),
                powerSaveModeSourceProvider = { args.powerSaveModeSource() },
            )
        }
    }
}
