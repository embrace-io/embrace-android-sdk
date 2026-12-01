package io.embrace.android.embracesdk.testcases.features.state

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * When the ordered recorder runs, what a part looks like when it does not, and what the recorder knowingly leaves undone.
 */
@Config(shadows = [ShadowActivityManager::class])
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderSwitchTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule()

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `default remote config keeps per-state spans and adds no journal, emb-states span or state stamp`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    embrace.logInfo("a-log")
                    checkNotNull(embrace.startSpan("a-span")).stop()
                    EmbraceInternalApi.internalInterface.reportState("test", "hosted", clock.now())
                    assertFalse(journalFile(partDirsOnDisk().last()).exists())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                part.assertRecordedWithoutTheRecorder()
                val log = checkNotNull(getSingleLogEnvelope().data.logs).single()
                assertEquals("a", log.attr("emb.state.test"))
                assertTrue(log.attributes.orEmpty().none { checkNotNull(it.key).startsWith(STATE_STEM) })

                // reportState left no usage attribute and no transition
                assertNull(part.findSessionPartSpan().attr("emb.usage.report_state"))
                assertEquals(listOf("a"), part.stateSpan("emb-state-test").events.orEmpty().mapNotNull { event ->
                    event.attributes?.singleOrNull { it.key == "emb.state.new_value" }?.data
                })

                // the app's receivers get no key of the recorder's either, and the resource is as the app left it
                val exported = logExporter.exportedLogs.map { it.attributes } + spanExporter.exportedSpans.map { it.attributes }
                assertTrue(exported.none { attributes -> attributes.keys.any { it.startsWith(STATE_STEM) } })
                assertNull(spanExporter.exportedSpans.first().resource.attributes["emb.process_identifier"])
                assertTrue(spanExporter.exportedSpans.any { it.name == "emb-state-test" })
            },
        )
    }

    @Test
    fun `reportState in preSdkStartAction leaves no usage attribute, no count and no change`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { EmbraceInternalApi.internalInterface.reportState("test", "too-soon", 1L) },
            testCaseAction = {
                recordSession { embrace.logInfo("a-log") }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.changeLog().eventsOf("test").isEmpty())
                assertEquals("UNKNOWN", checkNotNull(getSingleLogEnvelope().data.logs).single().stateValues()["test"])
                assertNull(part.findSessionPartSpan().attr("emb.usage.report_state"))
                listOf("state_undeclared_update", "state_change_time", "state_hosted_value").forEach {
                    assertNull(part.limitCount(it))
                }
            },
        )
    }

    @Test
    fun `with state capture disabled no journal file, emb-states span or state attribute is produced`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateV2Enabled = 100.0f,
                pctMultiFilePersistenceEnabled = 100.0f,
                pctStateCaptureEnabledV2 = 0.0f,
            ),
            testCaseAction = {
                recordSession {
                    embrace.logInfo("a-log")
                    checkNotNull(embrace.startSpan("a-span")).stop()

                    // the part's directory is there and holds no journal
                    assertTrue(partDirsOnDisk().isNotEmpty())
                    assertTrue(partDirsOnDisk().none { journalFile(it).exists() })
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLogOrNull())
                assertTrue(part.findSpansOfType(EmbType.State).isEmpty())
                val spanKeys = part.findSpansByName("a-span").single().attributes.orEmpty().mapNotNull { it.key }
                assertTrue(spanKeys.none { it.startsWith(STATE_STEM) })
                val logKeys = checkNotNull(getSingleLogEnvelope().data.logs).single().attributes.orEmpty().mapNotNull { it.key }
                assertTrue(logKeys.none { it.startsWith(STATE_STEM) || it.startsWith("emb.state.") })
            },
        )
    }

    @Test
    fun `single-file persistence keeps per-state spans and creates no journal`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctStateV2Enabled = 100.0f),
            testCaseAction = {
                recordSession { setTestState("a") }
            },
            assertAction = { getSingleSessionEnvelope().assertRecordedWithoutTheRecorder() },
        )
    }

    @Test
    fun `pct_rollouts lists ast only for a partial rollout on a device running the recorder`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctStateV2Enabled = 99.9f, pctMultiFilePersistenceEnabled = 100.0f),
            testCaseAction = {
                recordSession { setTestState("a") }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals("true", part.changeLog().attr("emb.private"))
                assertEquals(listOf("ast"), checkNotNull(part.resource?.extras?.get("pct_rollouts")).split(";"))
            },
        )
    }

    @Test
    fun `the application exit info log has no state attributes`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            setupAction = {
                setupFakeAeiData(listOf(TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "trace").toAeiObject()))
            },
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession { embrace.logInfo("a-log") }
            },
            assertAction = {
                val logs = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }
                val exit = logs.single { it.attr("emb.type") == EmbType.System.Exit.value }
                val keys = exit.attributes.orEmpty().mapNotNull { it.key }
                assertTrue(keys.none { it.startsWith(STATE_STEM) || it.startsWith("emb.state.") })
                assertEquals("a-log", logs.single { it.attr("emb.app.state.packed") != null }.body)
                val exported = logExporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.Exit.value }
                assertTrue(exported.attributes.keys.none { it.startsWith(STATE_STEM) || it.startsWith("emb.state.") })
            },
        )
    }

    @Test
    fun `connectivity changes still produce the legacy network status span next to the recorder's network state`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(networkConnectivityCapture = true)),
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WAN, true)
                    clock.tick(1_000)
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                }
            },
            assertAction = {
                // both representations of connectivity are present in one payload
                val part = getSingleSessionEnvelope()
                assertTrue(part.changeLog().eventsOf("network").isNotEmpty())
                assertTrue(part.findSpansOfType(EmbType.System.NetworkStatus).isNotEmpty())
            },
        )
    }

    @Test
    fun `a route with an id and a query string is recorded verbatim as the screen value`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "/product/8675309?ref=home", clock.now())
                    embrace.logInfo("a-log")
                }
            },
            assertAction = {
                // no normalisation is applied to the value
                val log = checkNotNull(getSingleLogEnvelope().data.logs).single()
                assertEquals("/product/8675309?ref=home", log.stateValues()["screen-automatic"])
                val listed = getSingleSessionEnvelope().changeLog().eventsOf("screen-automatic").map { it["emb.app.state.new_value"] }
                assertTrue("/product/8675309?ref=home" in listed)
            },
        )
    }

    @Test
    fun `without an app id the recorder stays off and exported telemetry has no state attributes`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            persistedRemoteConfig = RECORDER_ON,
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    embrace.logInfo("a-log")
                    checkNotNull(embrace.startSpan("a-span")).stop()
                }
            },
            assertAction = {
                // the recorder is enabled by a remote flag, and remote config is not fetched without an app id
                assertTrue(logExporter.exportedLogs.any { it.body == "a-log" })
                assertTrue(spanExporter.exportedSpans.any { it.name == "a-span" })
                val exported = logExporter.exportedLogs.map { it.attributes } + spanExporter.exportedSpans.map { it.attributes }
                assertTrue(exported.none { attributes -> attributes.keys.any { it.startsWith(STATE_STEM) } })
                assertTrue(logExporter.exportedLogs.none { it.eventName == "emb.app.state.change" })
            },
        )
    }

    private fun Envelope<SessionPartPayload>.assertRecordedWithoutTheRecorder() {
        assertNull(changeLogOrNull())
        assertTrue(findSpansOfType(EmbType.State).any { it.name == "emb-state-test" })
        val keys = data.spans.orEmpty().flatMap { span ->
            val onEvents = span.events.orEmpty().flatMap { it.attributes.orEmpty() }
            (span.attributes.orEmpty() + onEvents).mapNotNull { it.key }
        }
        assertTrue(keys.none { it.startsWith(STATE_STEM) })
        assertNull(resource?.extras?.get("pct_rollouts")?.takeIf { "ast" in it.split(";") })
    }

    private fun Envelope<SessionPartPayload>.stateSpan(name: String) = findSpansByName(name).single()

    private fun EmbraceActionInterface.setTestState(value: String) {
        clock.tick(1)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }
}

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
                assertEquals("a", log.attr("emb.state.test"))
                assertNull(log.attr("emb.app.state.packed"))
            },
        )
    }
}
