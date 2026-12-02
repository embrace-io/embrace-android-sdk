package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.tracing.data.SpanData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Chooses the state rendering for an app's own exporters: the app's receivers set the default and the local setting
 * takes precedence.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRenderingChoiceTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker, Worker.Background.StateReplayWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            // held, so a replay that was built would show as a waiting drain
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true
        }
    }

    private val appSpans = RecordingAppSpanExporter()

    @Test
    fun `an app that exports only spans gets no state events, and values on its spans by default`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { addAppLogExporter = false },
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = { recordSpanAcrossChange() },
            assertAction = {
                assertNoReplayBuilt()
                val exported = appSpans.awaitSpan(SPAN_NAME)
                assertNumbersMatchPayload(exported)
                assertEquals("before", exported.attributes[StateAttributeKeys.VALUE_PREFIX + TEST_STATE])
                assertEquals("during", exported.attributes[StateAttributeKeys.END_VALUE_PREFIX + TEST_STATE])
            },
        )
    }

    @Test
    fun `an app with log receivers defaults to spans that carry both sequence numbers and no values`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = { recordSpanAcrossChange() },
            assertAction = {
                val exported = appSpans.awaitSpan(SPAN_NAME)
                assertNumbersMatchPayload(exported)
                assertEquals(listOf(StateAttributeKeys.SEQ, StateAttributeKeys.END_SEQ), exported.attributes.keys.stateStemKeys())
            },
        )
    }

    @Test
    fun `the verbose setting puts values on spans even where the app receives logs`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { stateRenderingSetting = "verbose" },
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = { recordSpanAcrossChange() },
            assertAction = {
                val exported = appSpans.awaitSpan(SPAN_NAME)
                assertNumbersMatchPayload(exported)
                assertEquals("before", exported.attributes[StateAttributeKeys.VALUE_PREFIX + TEST_STATE])
                assertEquals("during", exported.attributes[StateAttributeKeys.END_VALUE_PREFIX + TEST_STATE])
            },
        )
    }

    @Test
    fun `the association setting keeps values off the spans of an app that exports only spans, which still gets no events`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = {
                addAppLogExporter = false
                stateRenderingSetting = "association"
            },
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = { recordSpanAcrossChange() },
            assertAction = {
                assertNoReplayBuilt()
                val exported = appSpans.awaitSpan(SPAN_NAME)
                assertNumbersMatchPayload(exported)
                assertEquals(listOf(StateAttributeKeys.SEQ, StateAttributeKeys.END_SEQ), exported.attributes.keys.stateStemKeys())
            },
        )
    }

    private fun EmbraceActionInterface.recordSpanAcrossChange() {
        recordSession {
            val testState = findDataSource<TestStateDataSource>()
            testState.onStateChange("before", clock.tick(10))
            val span = embrace.startSpan(SPAN_NAME)
            testState.onStateChange("during", clock.tick(10))
            clock.tick(10)
            span.stop()
        }
    }

    private fun assertNoReplayBuilt() {
        assertEquals(0, testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).submitCount)
    }

    private fun EmbracePayloadAssertionInterface.assertNumbersMatchPayload(exported: SpanData) {
        val session = getSingleSessionEnvelope()
        val stored = session.findSpanByName(SPAN_NAME)
        assertEquals(session.seqOfChange(TEST_STATE, "before"), stored.attributes.payloadAttribute(StateAttributeKeys.SEQ)?.toLong())
        assertEquals(session.seqOfChange(TEST_STATE, "during"), stored.attributes.payloadAttribute(StateAttributeKeys.END_SEQ)?.toLong())
        assertEquals(listOf(StateAttributeKeys.SEQ, StateAttributeKeys.END_SEQ), stored.stateStemAttributeKeys())

        assertEquals(session.seqOfChange(TEST_STATE, "before"), exported.attributes[StateAttributeKeys.SEQ])
        assertEquals(session.seqOfChange(TEST_STATE, "during"), exported.attributes[StateAttributeKeys.END_SEQ])
        assertTrue(exported.attributes[StateAttributeKeys.SEQ] is Long)
    }

    private companion object {
        const val SPAN_NAME = "work"
        const val TEST_STATE = "test"
    }
}
