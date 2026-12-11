package io.embrace.android.embracesdk.internal.instrumentation.view

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class ViewInstrumentationProviderTest {

    private lateinit var provider: ViewInstrumentationProvider

    @Before
    fun setUp() {
        provider = ViewInstrumentationProvider()
    }

    @Test
    fun `ViewDataSource is registered with activity capture following the config`() {
        listOf(true, false).forEach { captureActivities ->
            val args = FakeInstrumentationArgs(
                configService = FakeConfigService(
                    config = EmbraceConfig(
                        breadcrumb = { BreadcrumbConfig(captureActivities = { captureActivities }) },
                    ),
                ),
            )
            val dataSource = checkNotNull(provider.register(args).invoke()) as ViewDataSource
            dataSource.onDataCaptureEnabled()
            args.eventBus.emit(ActivityLifecycle.STARTED, Activity())
            assertEquals(if (captureActivities) 1 else 0, args.destination.createdSpans.size)
        }
    }
}
