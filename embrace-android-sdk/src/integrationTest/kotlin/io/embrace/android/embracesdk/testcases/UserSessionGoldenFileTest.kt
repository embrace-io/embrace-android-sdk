package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UserSessionRemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashDataSource
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.LogDiff
import io.embrace.android.embracesdk.testframework.assertions.SessionPartDiff
import io.embrace.android.embracesdk.testframework.assertions.UserSessionDiff
import io.embrace.android.embracesdk.testframework.assertions.assertLogPayloadMatchesGoldenFile
import io.embrace.android.embracesdk.testframework.assertions.assertPayloadsMatchGoldenFiles
import kotlinx.serialization.KSerializer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.zip.GZIPInputStream

/**
 * Verifies that the session part span and log payload emitted by the SDK for basic scenarios match
 * known-good JSON golden files.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class UserSessionGoldenFileTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var payloadStorageService: FakePayloadStorageService
    private val testSerializer = TestPlatformSerializer()

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(fakeStorageLayer = true).also {
            payloadStorageService = checkNotNull(it.fakePayloadStorageService)
        }
    }

    /**
     * Asserts that sessions and logs can be associated via user session IDs.
     */
    @Test
    fun `basic session part span and log payload association`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.logInfo("Hi")
                }
            },
            assertAction = {
                assertPayloadsMatchGoldenFiles(
                    UserSessionDiff(
                        SessionPartDiff(
                            envelope = getSingleSessionEnvelope(),
                            goldenFile = "user_session_basic_span.json",
                            logs = listOf(LogDiff(getSingleLogEnvelope(), "user_session_basic_log.json")),
                        ),
                    ),
                )
            }
        )
    }

    /**
     * Asserts that a log recorded in the background before the app ever foregrounds carries the
     * id of the flavour-pending user session created at process start, with an empty session
     * part ID.
     */
    @Test
    fun `log without user session`() {
        var pendingUserSessionId: String? = null
        testRule.runTest(
            testCaseAction = {
                embrace.logMessage("Hi", Severity.INFO, mapOf(EmbSessionAttributes.EMB_PRIVATE_SEND_MODE to "immediate"))
                pendingUserSessionId = checkNotNull(
                    testRule.services.sessionOrchestrator.currentUserSession()
                ).userSessionId
            },
            assertAction = {
                assertLogPayloadMatchesGoldenFile(
                    envelope = getSingleLogEnvelope(),
                    expectedUserSessionId = checkNotNull(pendingUserSessionId),
                    expectedSessionPartId = "",
                    goldenFile = "log_without_user_session.json",
                )
            }
        )
    }

    /**
     * Asserts that sessions and JVM crashes can be associated via user session IDs.
     *
     * Crash teardown shuts down the delivery scheduler, so the session and crash payloads are
     * persisted but not delivered to the fake server backend. We read them directly from storage instead.
     */
    @Test
    fun `JVM crash association`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    simulateJvmUncaughtException(RuntimeException("boom"))
                }
            },
            assertAction = {
                assertPayloadsMatchGoldenFiles(
                    UserSessionDiff(
                        SessionPartDiff(
                            envelope = payloadStorageService.getPersistedCrashedSession(),
                            goldenFile = "user_session_jvm_crash_span.json",
                            logs = listOf(
                                LogDiff(
                                    payloadStorageService.getPersistedCrashLog(),
                                    "user_session_jvm_crash_log.json",
                                ),
                            ),
                        ),
                    ),
                )
            }
        )
    }

    private fun FakePayloadStorageService.getPersistedCrashedSession(): Envelope<SessionPartPayload> {
        val metadata = storedPayloadMetadata().single {
            it.payloadType == PayloadType.SESSION && it.complete
        }
        return testSerializer.fromJson(
            GZIPInputStream(loadPayloadAsStream(metadata)),
            Envelope.sessionEnvelopeSerializer,
        )
    }

    /**
     * Asserts that sessions and NDK crashes can be associated via user session IDs.
     */
    @Test
    fun `NDK crash association`() {
        val sessionPartId = "1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d"
        val userSessionId = "2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e"
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val nativeCrash = NativeCrashData(
                        nativeCrashId = "test-crash-report-id",
                        sessionPartId = sessionPartId,
                        userSessionId = userSessionId,
                        timestamp = clock.now(),
                        crash = null,
                        symbols = null,
                    )
                    findDataSource<NativeCrashDataSource>().sendNativeCrash(
                        nativeCrash = nativeCrash,
                        userSessionProperties = emptyMap(),
                        metadata = emptyMap(),
                        deadProcessState = null,
                    )
                }
            },
            assertAction = {
                assertLogPayloadMatchesGoldenFile(
                    envelope = getSingleLogEnvelope(),
                    expectedUserSessionId = userSessionId,
                    expectedSessionPartId = sessionPartId,
                    goldenFile = "user_session_ndk_crash_log.json",
                )
            }
        )
    }


    /**
     * Asserts that sessions and AEI can be associated via user session IDs.
     */
    @Test
    fun `AEI association`() {
        val sessionPartId = "1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d"
        val userSessionId = "2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e"
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val nativeCrash = NativeCrashData(
                        nativeCrashId = "test-crash-report-id",
                        sessionPartId = sessionPartId,
                        userSessionId = userSessionId,
                        timestamp = clock.now(),
                        crash = null,
                        symbols = null,
                    )
                    findDataSource<NativeCrashDataSource>().sendNativeCrash(
                        nativeCrash = nativeCrash,
                        userSessionProperties = emptyMap(),
                        metadata = emptyMap(),
                        deadProcessState = null,
                    )
                }
            },
            assertAction = {
                assertLogPayloadMatchesGoldenFile(
                    envelope = getSingleLogEnvelope(),
                    expectedUserSessionId = userSessionId,
                    expectedSessionPartId = sessionPartId,
                    goldenFile = "user_session_ndk_crash_log.json",
                )
            }
        )
    }

    /**
     * Asserts that a user session can have multiple session parts.
     */
    @Test
    fun `user session with multiple parts`() {
        testRule.runTest(
            testCaseAction = {
                recordSession()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertPayloadsMatchGoldenFiles(
                    UserSessionDiff(
                        SessionPartDiff(sessions[0], "user_session_part_1.json"),
                        SessionPartDiff(sessions[1], "user_session_part_2.json"),
                    ),
                )
            }
        )
    }

    /**
     * Non-default values for emb.user_session_max_duration_seconds and emb.user_session_inactivity_timeout_seconds
     * are serialized in the payload.
     */
    @Test
    fun `session part span reflects configured max duration and inactivity timeout`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(
                    maxDurationSeconds = 7200,
                    inactivityTimeoutSeconds = 600,
                ),
            ),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                assertPayloadsMatchGoldenFiles(
                    UserSessionDiff(
                        SessionPartDiff(getSingleSessionEnvelope(), "user_session_custom_timeouts.json"),
                    ),
                )
            }
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
