package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateCaptureNoAppIdTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `an app with no app id gets nothing of the second version on what it exports`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("changed", clock.now())
                    embrace.logInfo(TELEMETRY_NAME)
                    embrace.startSpan(TELEMETRY_NAME)?.stop()
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                assertEquals(0, getSessionEnvelopes(0).size)
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.bodyText() == TELEMETRY_NAME }.single()
                assertEquals(emptyList<String>(), log.attributes.toStringMap().keys.filter(::isSecondVersionKey))
                val span = awaitSpans(1) { it.name == TELEMETRY_NAME }.single()
                assertEquals(emptyList<String>(), span.attributes.toStringMap().keys.filter(::isSecondVersionKey))
                // no change or snapshot event reached the app's exporter either
                assertEquals(0, awaitLogs(0) { record -> record.attributes.toStringMap().keys.any(::isSecondVersionKey) }.size)
            },
        )
    }

    private fun isSecondVersionKey(key: String): Boolean = key.startsWith(StateAttributeKeys.STEM)

    private companion object {
        const val TELEMETRY_NAME = "exported only"
    }
}
