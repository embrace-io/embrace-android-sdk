package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

internal class ScreenInstrumentationProviderTest {

    private lateinit var args: FakeInstrumentationArgs
    private val provider = ScreenInstrumentationProvider()

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs()
    }

    @Test
    fun `creates the data source by default`() {
        assertNotNull(provider.register(args).invoke())
    }

    @Test
    fun `creates no data source when screen tracking is off`() {
        args.configService.config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig(screenCaptureEnabled = { false }) },
        )
        assertNull(provider.register(args).invoke())
    }
}
