package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.testcases.features.state.support.attributeValue
import io.embrace.android.embracesdk.testcases.features.state.support.changeLogOrNull
import io.embrace.android.embracesdk.testcases.features.state.support.recorderTestRule
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * On the Java OpenTelemetry SDK the recorder never runs, whatever its switch says.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderJavaOtelTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule(OtelSdkMode.COMPAT)

    @Test
    fun `Java OTel mode keeps per-state spans and leaves ast out of pct_rollouts`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctStateV2Enabled = 99.9f, pctMultiFilePersistenceEnabled = 100.0f),
            testCaseAction = {
                recordSession {
                    clock.tick(1)
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("a-log")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLogOrNull())
                assertTrue(part.findSpansOfType(EmbType.State).any { it.name == "emb-state-test" })
                assertFalse("ast" in part.resource?.extras?.get("pct_rollouts").orEmpty().split(";"))
                val log = checkNotNull(getSingleLogEnvelope().data.logs).single()
                assertEquals("a", log.attributeValue("emb.state.test"))
                assertNull(log.attributeValue("emb.app.state.packed"))
            },
        )
    }
}
