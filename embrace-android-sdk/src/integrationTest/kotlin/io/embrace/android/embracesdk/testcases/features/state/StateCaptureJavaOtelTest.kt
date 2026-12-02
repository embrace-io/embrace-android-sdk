package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.session.getStateSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateCaptureJavaOtelTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule(OtelSdkMode.COMPAT)

    @Test
    fun `when the Java OpenTelemetry implementation is in use, the second version stays disabled and the first keeps running`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("changed", clock.now())
                    embrace.logInfo("on java")
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertFalse(envelope.hasStateChangeLog())
                assertNotNull(envelope.getStateSpan("emb-state-test"))
                assertEquals(emptyList<String>(), envelope.secondVersionKeys())
                assertEquals(emptyList<String>(), getSingleLogEnvelope().secondVersionKeys())
            },
        )
    }
}
