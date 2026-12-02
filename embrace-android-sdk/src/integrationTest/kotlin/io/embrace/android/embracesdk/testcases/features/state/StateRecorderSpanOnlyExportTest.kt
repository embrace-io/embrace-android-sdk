package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.state.support.RECORDER_ON
import io.embrace.android.embracesdk.testcases.features.state.support.limitCount
import io.embrace.android.embracesdk.testcases.features.state.support.recorderTestRule
import io.embrace.android.embracesdk.testcases.features.state.support.setTestState
import io.embrace.android.embracesdk.testcases.features.state.support.stateValues
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What an app gets when the only receiver registered is a span exporter.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderSpanOnlyExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule(ownExporters = SdkIntegrationTestRule.OwnExporters.NONE)

    private val spanExporter = FakeSpanExporter()

    @Test
    fun `with only a span exporter the default rendering puts state values on spans and emits no events`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    checkNotNull(embrace.startSpan("a-span")).stop()
                    embrace.logInfo("a-log")
                }
            },
            assertAction = {
                assertEquals("a", spanExporter.exportedSpans.single { it.name == "a-span" }.attributes["emb.app.state.value.test"])
                val events = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker)
                assertEquals(0, events.submitCount)
                assertEquals("a", checkNotNull(getSingleLogEnvelope().data.logs).single().stateValues()["test"])
                assertNull(getSingleSessionEnvelope().limitCount("state_change_event"))
            },
        )
    }

}
