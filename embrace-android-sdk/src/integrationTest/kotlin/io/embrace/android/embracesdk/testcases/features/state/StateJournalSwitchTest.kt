package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.journaledRemoteConfig
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Each way the journal of state changes is switched off: with any of them the SDK records state as it did before
 * there was a journal, and nothing of the journal is sent or stored.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class StateJournalSwitchTest(
    private val switchedOff: SwitchedOff,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(switchedOff.otelSdkMode) {
        EmbraceSetupInterface(workersToFake = inlineWorkers).apply {
            inlineWorkers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
            appExportsLogs = false
            appExportsSpans = false
        }
    }

    @Test
    fun `state is recorded as it was before, and nothing of the journal shows`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        var apiCallsCounted = false
        testRule.runTest(
            persistedRemoteConfig = switchedOff.remoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    test.onStateChange("first", clock.now())
                    embrace.logInfo("stamped as before")
                    checkNotNull(embrace.startSpan("as-before")).stop()
                    EmbraceInternalApi.internalInterface.reportState("test", "from-the-bridge", clock.now())
                    // only the SDK may write the logging-moment key, whatever the switch says
                    logger.emit(body = "sets the sdk's key", severityNumber = SeverityNumber.INFO) {
                        setStringAttribute(StateAttributes.OBSERVED_TIME, "forged")
                    }
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                // the state has its own span, as it had before, and nothing lists changes in one place
                assertEquals(1, part.findSpansByName("emb-state-test").size)
                assertTrue(part.findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).isEmpty())
                assertTrue(part.findSpansOfType(EmbType.State).all { it.name.orEmpty().startsWith("emb-state-") })

                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                val log = logs.single { it.body == "stamped as before" }
                assertEquals("first", log.attribute("emb.state.test"))

                val sent = part.data.spans.orEmpty().flatMap { span: Span -> span.attributes.orEmpty() } +
                    logs.flatMap { it.attributes.orEmpty() }
                assertTrue(sent.none { it.key.orEmpty().startsWith(StateAttributes.STEM) })
                assertNull(logs.single { it.body == "sets the sdk's key" }.attribute(StateAttributes.OBSERVED_TIME))

                val exported = logExporter.exportedLogs.flatMap { it.attributes.keys } +
                    spanExporter.exportedSpans.flatMap { it.attributes.keys }
                assertTrue(exported.none { it.startsWith(StateAttributes.STEM) })
                assertTrue(logExporter.exportedLogs.none { it.eventName.orEmpty().startsWith(StateAttributes.STEM) })
                // exporters registered by the app still see what the app wrote there
                assertEquals(
                    "forged",
                    logExporter.exportedLogs.single { it.body == "sets the sdk's key" }.attributes[StateAttributes.OBSERVED_TIME],
                )

                // the hosted call did nothing, and the internal interface's usage tally leaves it out
                assertEquals("first", getLogEnvelopes(1).single().getLastLog().attribute("emb.state.test"))
                apiCallsCounted = part.findSpansByName("emb-session").single().attributes.orEmpty()
                    .any { it.key.orEmpty().contains("report_state") }
                assertEquals(false, apiCallsCounted)
            },
        )
    }

    internal enum class SwitchedOff(val otelSdkMode: OtelSdkMode, val remoteConfig: RemoteConfig) {
        ROLLOUT_AT_ZERO(OtelSdkMode.REGULAR, journaledRemoteConfig().copy(pctStateJournalEnabled = 0f)),
        ROLLOUT_NOT_SET(OtelSdkMode.REGULAR, journaledRemoteConfig().copy(pctStateJournalEnabled = null)),
        PARTS_IN_ONE_FILE(OtelSdkMode.REGULAR, journaledRemoteConfig().copy(pctMultiFilePersistenceEnabled = 0f)),
        JAVA_OPEN_TELEMETRY(OtelSdkMode.COMPAT, journaledRemoteConfig()),
    }

    internal companion object {
        val inlineWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.StateReplayWorker,
            Worker.Background.NonIoRegWorker,
            Worker.Background.IoRegWorker,
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun switches(): List<Array<Any>> = SwitchedOff.entries.map { arrayOf<Any>(it) }
    }
}
