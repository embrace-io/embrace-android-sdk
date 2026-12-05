package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * v2 under the Java OTel implementation, which it does not support.
 */
@RunWith(AndroidJUnit4::class)
internal class StateOnJavaOpenTelemetryTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.COMPAT) {
        EmbraceSetupInterface(workersToFake = StateV2TestBase.FAKED_WORKERS).apply {
            StateV2TestBase.FAKED_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `compat OpenTelemetry mode falls back to v1 capture`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f, pctStateCaptureV2Enabled = 100f),
            testCaseAction = {
                recordSession { embrace.logInfo("in the part") }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                assertTrue(spans.none { it.name == "emb-states" })
                assertTrue(spans.any { it.name == "emb-state-test" })
                spans.forEach { span -> assertTrue(span.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true }) }
                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                logs.forEach { log -> assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true }) }
            },
        )
    }
}
