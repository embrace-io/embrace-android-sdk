package io.embrace.android.embracesdk.internal.instrumentation.view

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.datasource.DataSource
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceFactory

/**
 * Registers [ViewDataSource] whether or not activity capture is on, so that views started through the public API
 * are always captured.
 */
class ViewInstrumentationProvider : InstrumentationProvider {
    override fun register(args: InstrumentationArgs): DataSourceFactory<DataSource> {
        return {
            ViewDataSource(args = args, captureActivities = args.configService.config.breadcrumb.captureActivities)
        }
    }
}
