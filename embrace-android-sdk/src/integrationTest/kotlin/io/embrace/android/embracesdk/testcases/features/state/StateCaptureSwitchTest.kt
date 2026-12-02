package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.session.getStateSpan
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceOtelExportAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateCaptureSwitchTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `with the second version disabled, a part holds only the first version's states`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctStateV2Enabled = 0.0f, pctMultiFilePersistenceEnabled = 100.0f),
            testCaseAction = { recordPartWithTelemetry() },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertFalse(envelope.hasStateChangeLog())
                assertNotNull(envelope.getStateSpan("emb-state-test"))
                assertEquals(emptyList<String>(), envelope.secondVersionKeys())
                assertFalse(envelope.rolloutCodes().contains(ROLLOUT_CODE))

                val logEnvelope = getSingleLogEnvelope()
                assertEquals("changed", logEnvelope.getLogs { it.body == LOG_BODY }.single().attribute("emb.state.test"))
                assertEquals(emptyList<String>(), logEnvelope.secondVersionKeys())
            },
            otelExportAssertion = { assertNothingOfSecondVersionExported() },
        )
    }

    @Test
    fun `the second version stays off where its switch is not set`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            testCaseAction = { recordPartWithTelemetry() },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertFalse(envelope.hasStateChangeLog())
                assertNotNull(envelope.getStateSpan("emb-state-test"))
                assertEquals(emptyList<String>(), envelope.secondVersionKeys())
                assertEquals(emptyList<String>(), getSingleLogEnvelope().secondVersionKeys())
            },
            otelExportAssertion = { assertNothingOfSecondVersionExported() },
        )
    }

    @Test
    fun `turning the first version's switch off disables the second version too`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig().copy(pctStateCaptureEnabledV2 = 0.0f),
            // no state data source is registered with state capture off
            testCaseAction = { recordPartWithTelemetry(changeTestState = false) },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertFalse(envelope.hasStateChangeLog())
                assertNull(envelope.getStateSpan("emb-state-test"))
                assertEquals(emptyList<String>(), envelope.secondVersionKeys())
                assertEquals(emptyList<String>(), getSingleLogEnvelope().secondVersionKeys())
            },
            otelExportAssertion = { assertNothingOfSecondVersionExported() },
        )
    }

    @Test
    fun `if multi-file persistence is unavailable, the second version stays disabled and the first keeps running`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig().copy(pctMultiFilePersistenceEnabled = 0.0f),
            testCaseAction = { recordPartWithTelemetry() },
            assertAction = {
                assertFalse(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertFalse(envelope.hasStateChangeLog())
                assertNotNull(envelope.getStateSpan("emb-state-test"))
                assertEquals(emptyList<String>(), envelope.secondVersionKeys())
                assertEquals(emptyList<String>(), getSingleLogEnvelope().secondVersionKeys())
            },
            otelExportAssertion = { assertNothingOfSecondVersionExported() },
        )
    }

    @Test
    fun `a partial rollout of the second version is named in the envelope resource`() {
        testRule.runTest(
            // just under all devices, so the rollout is partial and still selects this device
            persistedRemoteConfig = stateCaptureV2RemoteConfig(pctStateV2Enabled = 99.9999f),
            testCaseAction = { recordPartWithTelemetry() },
            assertAction = {
                assertTrue(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertTrue(envelope.hasStateChangeLog())
                assertTrue(envelope.rolloutCodes().toString(), envelope.rolloutCodes().contains(ROLLOUT_CODE))
                assertTrue(getSingleLogEnvelope().rolloutCodes().contains(ROLLOUT_CODE))
            },
        )
    }

    @Test
    fun `a full rollout of the second version is not named in the envelope resource`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = { recordPartWithTelemetry() },
            assertAction = {
                assertTrue(testRule.services.configService.stateCaptureV2Enabled)
                val envelope = getSingleSessionEnvelope()
                assertTrue(envelope.hasStateChangeLog())
                assertFalse(envelope.rolloutCodes().contains(ROLLOUT_CODE))
                assertFalse(getSingleLogEnvelope().rolloutCodes().contains(ROLLOUT_CODE))
            },
        )
    }

    private fun EmbraceActionInterface.recordPartWithTelemetry(changeTestState: Boolean = true) {
        recordSession {
            if (changeTestState) {
                findDataSource<TestStateDataSource>().onStateChange("changed", clock.now())
            }
            embrace.logInfo(LOG_BODY)
            embrace.startSpan(SPAN_NAME)?.stop()
        }
    }

    private fun EmbraceOtelExportAssertionInterface.assertNothingOfSecondVersionExported() {
        awaitLogs(1) { it.bodyText() == LOG_BODY }
        awaitSpans(1) { it.name == SPAN_NAME }
        assertEquals(0, awaitLogs(0) { log -> log.attributes.toStringMap().keys.any { it.startsWith(StateAttributeKeys.STEM) } }.size)
        assertEquals(0, awaitSpans(0) { span -> span.attributes.toStringMap().keys.any { it.startsWith(StateAttributeKeys.STEM) } }.size)
    }

    private companion object {
        const val ROLLOUT_CODE = "ast"
        const val LOG_BODY = "while switched"
        const val SPAN_NAME = "while switched"
    }
}
