package io.embrace.android.embracesdk.testcases.session

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.assertions.findEventsOfType
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogsOfType
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.hasSpanSnapshotsOfType
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.assertSessionIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Asserts the SDK's behavior with background activity capture enabled and disabled: background parts are
 * recorded (with distinct ids) when enabled, and telemetry is handled correctly when disabled.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class BackgroundActivityCaptureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `bg activity messages are recorded`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                recordSession()
                clock.tick(30000)
                recordSession()
            },
            assertAction = {
                // filter out dupes from overwritten saves
                val bgActivities = getSessionEnvelopes(2, ProcessState.Background).distinctBy { it.getSessionPartId() }
                assertEquals(2, bgActivities.size)

                val first = bgActivities[0]
                assertFalse(first.hasSpanSnapshotsOfType(EmbType.Ux.Session))

                // ID should be different for each
                assertNotEquals(first.getSessionPartId(), bgActivities[1].getSessionPartId())
            }
        )
    }

    @Test
    fun `recording telemetry in the background when background activity is disabled does the right thing`() {
        var traceStopMs: Long = -1
        lateinit var trace: EmbraceSpan

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    trace = checkNotNull(embrace.startSpan("test-trace"))
                }

                traceStopMs = clock.tick(100L)
                assertTrue(trace.end())

                // Check what should and shouldn't be logged when there is no background activity and the app is in the background
                assertTrue(embrace.isStarted)
                assertFalse(embrace.currentUserSessionId.isNullOrBlank())
                assertTrue(embrace.deviceId.isNotBlank())
                assertEquals(NoopEmbraceSdkSpan, embrace.startSpan("test"))
                embrace.logMessage("error", Severity.Error)

                embrace.addBreadcrumb("not-logged")
                clock.tick(10_000L)

                embrace.logMessage("info")

                recordSession {
                    assertFalse(embrace.currentUserSessionId.isNullOrBlank())
                    embrace.addBreadcrumb("logged")
                    embrace.logMessage("warning", Severity.Warning)
                    embrace.logMessage("sent-after-session", Severity.Error)
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                getSessionEnvelopes(0, ProcessState.Background)

                val logs = getLogEnvelopes(2).flatMap { it.getLogsOfType(EmbType.System.Log) }
                with(logs[0]) {
                    assertEquals("error", body)
                    attributes?.assertMatches(
                        mapOf(
                            EmbSessionAttributes.EMB_STATE to "background"
                        )
                    )
                    val sid = attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID)
                    assertFalse(sid.isNullOrBlank())
                }
                with(logs[1]) {
                    assertEquals("info", body)
                    attributes?.assertMatches(
                        mapOf(
                            EmbSessionAttributes.EMB_STATE to "background"
                        )
                    )
                    assertFalse(attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID).isNullOrBlank())
                }
                with(logs[2]) {
                    assertEquals("warning", body)
                    attributes?.assertMatches(
                        mapOf(
                            EmbSessionAttributes.EMB_STATE to "foreground",
                            EmbSessionAttributes.EMB_USER_SESSION_ID to sessions[1].getUserSessionId()
                        )
                    )
                }

                val secondSession = sessions[1]
                with(logs[3]) {
                    assertEquals("sent-after-session", body)
                    attributes?.assertMatches(
                        mapOf(
                            EmbSessionAttributes.EMB_STATE to "foreground",
                            EmbSessionAttributes.EMB_USER_SESSION_ID to secondSession.getUserSessionId()
                        )
                    )
                }

                with(secondSession) {
                    with(findSessionPartSpan()) {
                        with(findEventsOfType(EmbType.System.Breadcrumb)) {
                            assertEquals(1, size)
                            single().attributes?.assertMatches(
                                mapOf(
                                    "message" to "logged"
                                )
                            )
                        }
                    }

                    // delivered in the next part's payload, but its ids name the part it started in and it has no
                    // end link because it ended while no part existed
                    with(checkNotNull(data.spans?.find { it.name == "test-trace" })) {
                        assertEquals(traceStopMs, endTimeNanos?.nanosToMillis())
                        assertEquals(
                            sessions[0].getSessionPartId(),
                            attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID),
                        )
                        assertEquals(
                            sessions[0].getUserSessionId(),
                            attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID),
                        )
                        assertTrue(links.isNullOrEmpty())
                    }
                }
            }
        )
    }

    @Test
    fun `session part span and payloads structurally correct`() {
        var session1StartMs: Long = -1
        var session1EndMs: Long = -1
        var session2StartMs: Long = -1
        var session2EndMs: Long = -1

        testRule.runTest(
            testCaseAction = {
                with(recordSession(isBackgroundActivityEnabled = false)) {
                    session1StartMs = startTimeMs
                    session1EndMs = endTimeMs
                }
                clock.tick(15000)
                with(recordSession(isBackgroundActivityEnabled = false)) {
                    session2StartMs = startTimeMs
                    session2EndMs = endTimeMs
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                val session1 = sessions[0]
                val session2 = sessions[1]
                assertEquals(2, sessions.size)
                assertEquals(0, getSessionEnvelopes(0, ProcessState.Background).size)

                assertEquals(session1.metadata, session2.metadata)
                assertEquals(
                    session1.resource?.copy(screenResolution = null, jailbroken = null),
                    session2.resource?.copy(screenResolution = null, jailbroken = null)
                )
                assertEquals(session1.version, session2.version)
                assertEquals(session1.type, session2.type)

                val sessionPartSpan1 = session1.findSessionPartSpan()
                val sessionPartSpan2 = session2.findSessionPartSpan()

                // each part carries all three session ids, present and consistent (session.id == emb.user_session_id)
                session1.assertSessionIds()
                session2.assertSessionIds()

                sessionPartSpan1.assertExpectedSessionPartSpanAttributes(
                    startMs = session1StartMs,
                    endMs = session1EndMs,
                    coldStart = true,
                )

                sessionPartSpan2.assertExpectedSessionPartSpanAttributes(
                    startMs = session2StartMs,
                    endMs = session2EndMs,
                    coldStart = false,
                )

                assertNotEquals(
                    sessionPartSpan1.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID),
                    sessionPartSpan2.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
                )

                assertEquals(
                    sessionPartSpan1.attributes?.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
                    sessionPartSpan2.attributes?.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)
                )
            }
        )
    }

    private fun Span.assertExpectedSessionPartSpanAttributes(
        startMs: Long,
        endMs: Long,
        coldStart: Boolean,
    ) {
        assertEquals(startMs, startTimeNanos?.nanosToMillis())
        assertEquals(endMs, endTimeNanos?.nanosToMillis())
        attributes?.assertMatches(
            mapOf(
                EmbSessionAttributes.EMB_COLD_START to coldStart,
                EmbSessionAttributes.EMB_STATE to "foreground",
                EmbSessionAttributes.EMB_CLEAN_EXIT to "true",
                EmbSessionAttributes.EMB_TERMINATED to "false",
                EmbSessionAttributes.EMB_SESSION_START_TYPE to "state",
                EmbSessionAttributes.EMB_SESSION_END_TYPE to "state",
            )
        )
        with(checkNotNull(attributes)) {
            assertFalse(findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER).isNullOrBlank())
            assertFalse(findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID).isNullOrBlank())
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
