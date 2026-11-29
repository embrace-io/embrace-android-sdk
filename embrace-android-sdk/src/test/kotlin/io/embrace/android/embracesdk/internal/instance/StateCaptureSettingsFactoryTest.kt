package io.embrace.android.embracesdk.internal.instance

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class StateCaptureSettingsFactoryTest {

    private val clock = FakeClock(10_000_000L)

    @Test
    fun `the recorder is used only when the app state switch, state capture and multi-file persistence are all on`() {
        assertTrue(settings(appState = true, stateCapture = true, multiFile = true).enabled)
        assertFalse(settings(appState = false, stateCapture = true, multiFile = true).enabled)
        assertFalse(settings(appState = true, stateCapture = false, multiFile = true).enabled)
        assertFalse(settings(appState = true, stateCapture = true, multiFile = false).enabled)
    }

    /**
     * Documents current behavior: the switch is a remote percentage that defaults to off, so an app with no app id (and so no
     * remote configuration) does not use the recorder. This fails once the default turns on.
     */
    @Test
    fun `the switch is off by default, so an app without remote configuration does not use the recorder`() {
        val config = EmbraceConfig(
            autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { true }) },
            persistence = { PersistenceConfig(multiFileEnabled = { true }) },
        )
        val settings = createStateCaptureSettings(
            FakeConfigService(config = config, appId = ""),
            clock,
            clock.now(),
            BuildVersionChecker,
            FakeInternalTelemetryService(),
        )
        assertFalse(settings.enabled)
    }

    @Test
    fun `the process start is no later than the sdk start and dropped changes are counted in internal telemetry`() {
        val telemetry = FakeInternalTelemetryService()
        val sdkStart = clock.now()
        val settings =
            settings(appState = true, stateCapture = true, multiFile = true, telemetry = telemetry, sdkStart = sdkStart)
        assertTrue(settings.processStartMs <= sdkStart)
        settings.counter.count(StateCount.TIME_REFUSED)
        assertEquals(1, telemetry.appliedLimits.count { it.first == StateCount.TIME_REFUSED.telemetryName })
    }

    private fun settings(
        appState: Boolean,
        stateCapture: Boolean,
        multiFile: Boolean,
        telemetry: FakeInternalTelemetryService = FakeInternalTelemetryService(),
        sdkStart: Long = clock.now(),
    ) = createStateCaptureSettings(
        FakeConfigService(
            config = EmbraceConfig(
                appState = { AppStateConfig(enabled = { appState }) },
                autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { stateCapture }) },
                persistence = { PersistenceConfig(multiFileEnabled = { multiFile }) },
            ),
        ),
        clock,
        sdkStart,
        BuildVersionChecker,
        telemetry,
    )
}
