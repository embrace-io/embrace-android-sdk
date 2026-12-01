package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * On the Java OpenTelemetry implementation the second version of state capture does nothing and the first one runs.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2JavaOtelTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.COMPAT) { stateV2Setup() }

    @Test
    fun `on the java implementation the first version runs even with the switch on`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLog())
                assertTrue(part.data.spans.orEmpty().any { it.name == "emb-state-test" })
                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("a", log.attr("emb.state.test"))
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
            },
        )
    }
}
