package io.embrace.android.embracesdk.internal.vitals

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class VitalsInstrumentationProviderTest {

    @Test
    fun `registers instrumentation`() {
        val application: Application = ApplicationProvider.getApplicationContext()
        assertNotNull(VitalsInstrumentationProvider().register(FakeInstrumentationArgs(application)))
    }

    @Test
    fun `creates the data source only when smoothness capture and screen tracking are both enabled`() {
        val args = FakeInstrumentationArgs(ApplicationProvider.getApplicationContext<Application>())
        val provider = VitalsInstrumentationProvider()
        val created = listOf(false to false, true to false, false to true, true to true).map { (smoothness, screens) ->
            args.configService.config = EmbraceConfig(
                autoDataCapture = {
                    AutoDataCaptureConfig(smoothnessCaptureEnabled = { smoothness }, screenCaptureEnabled = { screens })
                },
            )
            checkNotNull(provider.register(args)).invoke() != null
        }
        assertEquals(listOf(false, false, false, true), created)
    }
}
