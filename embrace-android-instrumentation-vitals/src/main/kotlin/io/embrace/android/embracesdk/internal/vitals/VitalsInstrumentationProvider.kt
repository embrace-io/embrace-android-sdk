package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.datasource.DataSource
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceFactory

/**
 * SPI entry point for the mobile vitals instrumentation. Off unless smoothness capture is enabled, and whenever screen
 * tracking is off: the vitals rely on the screen starts and stops [ScreenInstrumentationProvider] emits.
 */
class VitalsInstrumentationProvider : InstrumentationProvider {

    override fun register(args: InstrumentationArgs): DataSourceFactory<DataSource>? {
        return {
            val autoDataCapture = args.configService.config.autoDataCapture
            if (autoDataCapture.smoothnessCaptureEnabled && autoDataCapture.screenCaptureEnabled) {
                VitalsDataSource(args)
            } else {
                null
            }
        }
    }
}
