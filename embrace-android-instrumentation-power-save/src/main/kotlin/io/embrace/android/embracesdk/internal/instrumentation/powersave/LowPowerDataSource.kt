package io.embrace.android.embracesdk.internal.instrumentation.powersave

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceImpl
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker

class LowPowerDataSource internal constructor(
    private val args: InstrumentationArgs,
    private val backgroundWorker: BackgroundWorker,
    provider: Provider<PowerSaveModeSource?>,
) : DataSourceImpl(
    args = args,
    limitStrategy = UpToLimitStrategy { MAX_CAPTURED_POWER_MODE_INTERVALS },
    instrumentationName = "low_power_data_source",
) {

    private companion object {
        private const val MAX_CAPTURED_POWER_MODE_INTERVALS = 100
    }

    private val receiver =
        PowerSaveModeReceiver(args.errorHandler, provider, backgroundWorker, ::onPowerSaveModeChanged)
    private var span: SpanToken? = null

    override fun onDataCaptureEnabled() = receiver.register(args.context)

    override fun onDataCaptureDisabled() = receiver.unregister(args.context)

    fun onPowerSaveModeChanged(powerSaveMode: Boolean) {
        val activeSpan = span

        if (powerSaveMode && activeSpan == null) {
            captureTelemetry {
                startSpanCapture(SchemaType.LowPower, clock.now())?.apply {
                    span = this
                }
            }
        } else if (!powerSaveMode && activeSpan != null) {
            // stops the span
            activeSpan.stop()
            span = null
        }
    }
}
