package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLogOrNull
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * States on a device that runs the OpenTelemetry implementation the state recorder does not run on.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateOnJavaOpenTelemetryTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.COMPAT)

    @Test
    fun `compat otel implementation keeps per-state spans regardless of the flag`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("after-a")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val log = getSingleLogEnvelope().getLastLog()

                assertTrue(envelope.findSpansOfType(EmbType.State).any { it.name == "emb-state-test" })
                assertNull(envelope.findChangeLogOrNull())
                assertEquals("a", log.attribute("emb.state.test"))
                assertTrue(checkNotNull(log.attributes).none { it.key.orEmpty().startsWith("emb.app.state.") })
                assertTrue(envelope.resource?.extras?.get("pct_rollouts").orEmpty().split(";").none { it == "ast" })
            },
        )
    }
}
