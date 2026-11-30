package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashDataSource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What the SDK sends of app state whenever the newer state model does not run, which has to be what it sent before that model
 * existed.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2SwitchTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR, ::stateV2Setup)

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `with no switch for the newer state model the older one runs alone`() {
        assertOlderModelRunsAlone(RemoteConfig(pctStateCaptureEnabledV2 = 100f, pctMultiFilePersistenceEnabled = 100f))
    }

    @Test
    fun `with the newer state model switched off the older one runs alone`() {
        assertOlderModelRunsAlone(stateV2RemoteConfig(pctStateV2 = 0f))
    }

    @Test
    fun `single-file persistence keeps the older state model in charge`() {
        assertOlderModelRunsAlone(stateV2RemoteConfig(multiFile = false))
    }

    @Test
    fun `with the older state capture switched off neither state model captures anything`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateCaptureEnabledV2 = 0f,
                pctStateV2Enabled = 100f,
                pctMultiFilePersistenceEnabled = 100f,
            ),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Hosted", clock.now())
                    embrace.logMessage("a log", Severity.INFO)
                    embrace.startSpan("a span")?.stop()
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateV2Enabled)
                val part = getSingleSessionEnvelope()
                assertEquals(emptyList<String?>(), part.findSpansOfType(EmbType.State).map { it.name })
                val log = getSingleLogEnvelope().getLogs { it.body == "a log" }.single()
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.state.") == true })
                assertNothingOfTheNewerModel()
            },
        )
    }

    @Test
    fun `with the newer state model off a log the SDK backdates still records both of its times`() {
        var crashedAt = 0L
        var sentAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(pctStateV2 = 0f),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    sentAt = clock.now()
                    crashedAt = sentAt - 5_000
                    findDataSource<NativeCrashDataSource>().sendNativeCrash(
                        nativeCrash = NativeCrashData(
                            nativeCrashId = "an-earlier-crash",
                            sessionPartId = "1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d",
                            userSessionId = "2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e",
                            timestamp = crashedAt,
                            crash = null,
                            symbols = null,
                        ),
                        userSessionProperties = emptyMap(),
                        metadata = emptyMap(),
                    )
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateV2Enabled)
                val crashType = EmbType.System.NativeCrash.value

                // in the payload the log keeps the time of the crash, and one attribute holds the moment it was written
                val stored = getSingleLogEnvelope().getLogs { it.attr("emb.type") == crashType }.single()
                assertEquals(crashedAt * 1_000_000, stored.timeUnixNano)
                assertEquals((sentAt * 1_000_000).toString(), stored.attr(LOGGED_AT))

                // the app's exporter gets the two in the record's own two time fields, and not the attribute
                val exported = logExporter.exportedLogs.single { it.attributes["emb.type"] == crashType }
                assertEquals(crashedAt * 1_000_000, exported.timestamp)
                assertEquals(sentAt * 1_000_000, exported.observedTimestamp)
                assertFalse(exported.attributes.containsKey(LOGGED_AT))
            },
        )
    }

    @Test
    fun `with the newer state model off, whatever an app puts under the logged-at key is missing from the payload too`() {
        testRule.assertAppValueUnderLoggedAtKeyIsNotStored(stateV2RemoteConfig(pctStateV2 = 0f), logExporter) {
            assertFalse(testRule.services.configService.stateV2Enabled)
        }
    }

    private fun assertOlderModelRunsAlone(config: RemoteConfig) {
        var loggedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = config,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logMessage("after a", Severity.INFO)
                    val span = embrace.startSpan("across b")
                    reportTestState("b")
                    span?.stop()
                    // a hosted SDK's report goes nowhere
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Hosted", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("test", "Hosted", clock.now())

                    clock.tick(3_000)
                    loggedAt = clock.now()
                    testRule.services.otelSdkWrapper.sdkLogger.emit(
                        body = "timed two seconds back",
                        timestamp = (loggedAt - 2_000) * 1_000_000,
                        observedTimestamp = loggedAt * 1_000_000,
                    )
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateV2Enabled)

                // per-state spans listing the transitions, and the legacy per-state log attribute
                val part = getSingleSessionEnvelope()
                val stateSpans = part.findSpansOfType(EmbType.State)
                assertTrue(stateSpans.none { it.name == "emb-states" })
                val testState = stateSpans.single { it.name == "emb-state-test" }
                assertEquals(listOf("a", "b"), testState.events.orEmpty().map { it.attr("emb.state.new_value") })
                assertTrue(stateSpans.any { it.name == "emb-state-network" })
                assertTrue(stateSpans.none { span -> span.events.orEmpty().any { it.attr("emb.state.new_value") == "Hosted" } })
                val log = getSingleLogEnvelope().getLogs { it.body == "after a" }.single()
                assertEquals("a", log.attr("emb.state.test"))

                // which model runs has no say in whether a log tells when it was written
                assertNull(log.attr(LOGGED_AT))
                val backdated = getSingleLogEnvelope().getLogs { it.body == "timed two seconds back" }.single()
                assertEquals((loggedAt * 1_000_000).toString(), backdated.attr(LOGGED_AT))
                assertEquals((loggedAt - 2_000) * 1_000_000, backdated.timeUnixNano)

                assertNothingOfTheNewerModel()
                assertFalse(testRule.services.otelSdkConfig.stateEventsWanted)

                // with the newer model off, the hosted call leaves no trace in the interface usage counters
                assertNull(checkNotNull(part.getSessionPartSpan()).attr("emb.usage.report_state"))
            },
        )
    }

    /**
     * Nothing delivered or handed to the app's own receivers has a key under the newer model's stem, and no event of its is made.
     */
    private fun EmbracePayloadAssertionInterface.assertNothingOfTheNewerModel() {
        val part = getSingleSessionEnvelope()
        val spans = part.data.spans.orEmpty() + part.data.spanSnapshots.orEmpty()
        spans.forEach { span ->
            assertTrue(span.name, span.attributes.orEmpty().none { it.key.isOfTheNewerModel() })
            span.events.orEmpty().forEach { event ->
                assertTrue(event.name, event.attributes.orEmpty().none { it.key.isOfTheNewerModel() })
            }
        }
        getSingleLogEnvelope().getLogs { true }.forEach { log ->
            assertTrue(log.body, log.attributes.orEmpty().none { it.key.isOfTheNewerModel() })
        }
        spanExporter.exportedSpans.forEach { span ->
            assertTrue(span.name, span.attributes.keys.none { it.isOfTheNewerModel() })
        }
        assertTrue(logExporter.exportedLogs.isNotEmpty())
        logExporter.exportedLogs.forEach { log ->
            assertTrue(log.attributes.keys.none { it.isOfTheNewerModel() })
            assertFalse(log.eventName.isOfTheNewerModel())
            assertFalse(log.resource.attributes.containsKey("emb.process_identifier"))
        }
    }

    private fun String?.isOfTheNewerModel(): Boolean = this?.startsWith("emb.app.state.") == true

    private companion object {
        const val LOGGED_AT = "emb.observed_time_unix_nano"
    }
}
