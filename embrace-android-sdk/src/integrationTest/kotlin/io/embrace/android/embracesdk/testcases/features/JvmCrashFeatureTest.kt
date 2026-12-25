package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.assertions.assertOtelLogReceived
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.getStartTime
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.hasLinkToEmbraceSpan
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.attrs.toEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UserSessionRemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LegacyExceptionInfo
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanProto
import io.embrace.android.embracesdk.internal.utils.getSafeStackTrace
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule.Companion.DEFAULT_SDK_START_TIME_MS
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.persistedSessionParts
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.LogAttributes
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.io.File
import java.util.zip.GZIPInputStream

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class JvmCrashFeatureTest(
    private val persistenceMode: PersistenceMode,
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var payloadStorageService: FakePayloadStorageService

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode, persistenceMode) {
        EmbraceSetupInterface(
            fakeStorageLayer = true,
            workersToFake = listOf(
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.PersistenceWorker,
            ),
        ).apply {
            getFakeErrorHandler().throwOnSdkError = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
        }.also {
            payloadStorageService = checkNotNull(it.fakePayloadStorageService)
        }
    }

    private val testException = RuntimeException("Boom!")
    private val serializer = EmbraceSerializer()
    private val testSerializer = TestPlatformSerializer()
    private var crashTimeMs = 0L

    @Before
    fun before() {
        crashTimeMs = 0L
    }

    @Test
    fun `app crash generates an OTel Log and matches the crashId in the session`() {
        var spanStartedAfterCrash: EmbraceSpan? = null
        testRule.runTest(
            testCaseAction = {
                crashTimeMs = recordSession {
                    embrace.addUserSessionProperty("foo", "bar", PropertyScope.Permanent)
                    embrace.startSpan("active-at-crash")
                    simulateJvmUncaughtException(testException)
                    spanStartedAfterCrash = embrace.startSpan("started-after-crash")
                }.actionTimeMs
            },
            assertAction = {
                val session = payloadStorageService.getPersistedSession()
                assertEquals(0, session.data.spanSnapshots?.size)
                assertFalse(checkNotNull(spanStartedAfterCrash).isRecording)
                val sessionPartSpan = checkNotNull(session.getSessionPartSpan())
                val activeAtCrash = checkNotNull(session.data.spans?.single { it.name == "active-at-crash" })
                assertEquals(Span.Status.Error, activeAtCrash.status)
                assertTrue(activeAtCrash.hasLinkToEmbraceSpan(sessionPartSpan, LinkType.EndSessionPart))
                assertTrue(sessionPartSpan.hasLinkToEmbraceSpan(activeAtCrash, LinkType.EndedIn))
                val crash = payloadStorageService.getPersistedCrashLog().getLastLog().apply {
                    assertCrash(
                        state = "foreground",
                        crashIdFromSession = session.getCrashedId(),
                        crashTimeMs = crashTimeMs,
                    )
                }

                assertEquals("bar", crash.attributes?.single { it.key == "foo".toEmbraceAttributeName() }?.data)
            }
        )
    }

    @Test
    fun `app crash persists the session part span even though its write was still enqueued`() {
        assumeTrue(persistenceMode == PersistenceMode.MultiFile)
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    crashTimeMs = clock.now()
                    simulateJvmUncaughtException(testException)
                }
            },
            assertAction = {
                val crashLog = payloadStorageService.getPersistedCrashLog().getLastLog()
                val sessionPartId = checkNotNull(
                    crashLog.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
                )

                // assert disk was written synchronously by the crash teardown
                val sessionSpan = checkNotNull(readSessionSpanOnDisk(sessionPartId)) {
                    "no session span was persisted for part $sessionPartId"
                }
                assertEquals(crashTimeMs.millisToNanos(), sessionSpan.end_time_unix_nano)
            }
        )
    }

    @Test
    fun `app crash in the background generates a crash log`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                crashTimeMs = clock.now()
                simulateJvmUncaughtException(testException)
            },
            assertAction = {
                val ba = payloadStorageService.getPersistedSession(ProcessState.Background)
                assertEquals(0, ba.data.spanSnapshots?.size)
                payloadStorageService.getPersistedCrashLog().getLastLog().assertCrash(
                    crashIdFromSession = ba.getCrashedId(),
                    crashTimeMs = crashTimeMs,
                )
            }
        )
    }

    @Test
    fun `app crash in the background generates a crash log even if background activity disabled`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                crashTimeMs = clock.now()
                simulateJvmUncaughtException(testException)
            },
            assertAction = {
                val crashLog = payloadStorageService.getPersistedCrashLog().getLastLog()
                crashLog.assertCrash(
                    crashIdFromSession = null,
                    crashTimeMs = crashTimeMs,
                )
                val attrs = checkNotNull(crashLog.attributes)
                val userSessionId = attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID)
                assertFalse(userSessionId.isNullOrBlank())
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) ?: "")
            }
        )
    }

    @Test
    fun `crash after the background-startup window with capture off carries the background-only user session id`() {
        var windowUserSessionId = ""
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                windowUserSessionId = checkNotNull(embrace.currentUserSessionId)
                clock.tick(6_000L)
                testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).runCurrentlyBlocked()
                simulateJvmUncaughtException(testException)
            },
            assertAction = {
                val attrs = checkNotNull(payloadStorageService.getPersistedCrashLog().getLastLog().attributes)
                assertFalse(windowUserSessionId.isBlank())
                assertEquals(windowUserSessionId, attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(true, testRule.services.sessionOrchestrator.currentUserSession()?.isBackgroundOnly)
            }
        )
    }

    @Test
    fun `crash between parts with capture off carries the user session id and no part id`() {
        var userSessionId = ""
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                recordSession { userSessionId = checkNotNull(embrace.currentUserSessionId) }
                simulateJvmUncaughtException(testException)
            },
            assertAction = {
                val attrs = checkNotNull(payloadStorageService.getPersistedCrashLog().getLastLog().attributes)
                assertEquals(userSessionId, attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
            }
        )
    }

    @Test
    fun `crash in background after inactivity kills the user session with bg disabled carries empty session ids`() {
        lateinit var nonIoWorker: BlockingScheduledExecutorService
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30)
            ),
            setupAction = {
                nonIoWorker = getFakedWorkerExecutor(Worker.Background.NonIoRegWorker)
            },
            testCaseAction = {
                recordSession()
                clock.tick(30L * 1_000L + 1_000L)
                nonIoWorker.runCurrentlyBlocked()
                crashTimeMs = clock.now()
                simulateJvmUncaughtException(testException)
            },
            assertAction = {
                val crashLog = payloadStorageService.getPersistedCrashLog().getLastLog()
                crashLog.assertCrash(
                    crashIdFromSession = null,
                    crashTimeMs = crashTimeMs,
                    hasSession = false,
                )
                val attrs = checkNotNull(crashLog.attributes)
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID) ?: "")
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) ?: "")
            }
        )
    }

    @Test
    fun `resurrected session part is preserved when a JVM crash happens after startup`() {
        lateinit var ioWorker: BlockingScheduledExecutorService
        lateinit var nonIoWorker: BlockingScheduledExecutorService
        val resurrectedSessionId = when (persistenceMode) {
            PersistenceMode.SingleFile -> "aabbccdd11223344aabbccdd11223344"
            PersistenceMode.MultiFile -> leaveDeadSessionPart()
        }
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            setupAction = {
                when (persistenceMode) {
                    PersistenceMode.SingleFile -> persistExpiredUserSession(
                        sdkStartTimeMs = DEFAULT_SDK_START_TIME_MS - 100_0000,
                        userSessionId = resurrectedSessionId,
                        cacheIncompletePartPayload = true,
                    )
                    PersistenceMode.MultiFile -> getClock().tick(60_000)
                }
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
                nonIoWorker = getFakedWorkerExecutor(Worker.Background.NonIoRegWorker)
            },
            testCaseAction = {
                crashTimeMs = clock.now()
                ioWorker.runCurrentlyBlocked()
                nonIoWorker.runCurrentlyBlocked()

                // the resurrected session is delivered on real workers, and receiving the crash stops delivery, so wait for
                // the delivery before crashing
                waitUntilConditionMet(
                    dataProvider = payloadStorageService::deletedPayloadMetadata,
                    condition = { deleted ->
                        deleted.any { it.payloadType == PayloadType.Session && it.complete && it.timestamp < crashTimeMs }
                    },
                    errorMessageSupplier = { "Timeout waiting for the resurrected session to be delivered" },
                )
                simulateJvmUncaughtException(testException)
                ioWorker.runCurrentlyBlocked()
                nonIoWorker.runCurrentlyBlocked()
            },
            assertAction = {
                // The resurrected session is delivered normally and is not associated with the crash.
                val resurrectedSession = getSingleSessionEnvelope(ProcessState.Foreground)
                assertEquals(resurrectedSessionId, resurrectedSession.getUserSessionId())
                assertNull(resurrectedSession.getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))

                // The crashing process's own session part is held back during teardown, persisted, and carries the crash id.
                val ba = payloadStorageService.getPersistedSession(ProcessState.Background)
                assertEquals(crashTimeMs, ba.getStartTime())
                payloadStorageService.getPersistedCrashLog().getLastLog().assertCrash(
                    crashIdFromSession = ba.getCrashedId(),
                    crashTimeMs = crashTimeMs,
                    hasSession = true,
                )
            }
        )
    }

    @Test
    fun `JVM crash is persisted exactly once and is not delivered during teardown`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    simulateJvmUncaughtException(testException)
                }
            },
            assertAction = {
                val crashEnvelopes = payloadStorageService.storedPayloadMetadata().filter {
                    it.payloadType == PayloadType.JvmCrash
                }
                assertEquals(1, crashEnvelopes.size)
                assertTrue(crashEnvelopes.single().complete)
                assertEquals(0, getLogEnvelopes(0).size)
            }
        )
    }

    @Test
    fun `crash teardown does not produce duplicate complete session payloads`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    simulateJvmUncaughtException(testException)
                }
            },
            assertAction = {
                assertEquals(1, payloadStorageService.persistedSessionParts().size)
                assertTrue(
                    payloadStorageService.storedPayloadMetadata().none { it.payloadType == PayloadType.Session && !it.complete },
                )
            }
        )
    }

    @Test
    fun `React Native crash generates an OTel Log and matches the crashId in the session`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                project = FakeProjectConfig(
                    appId = "abcde",
                    appFramework = "react_native"
                )
            ),
            testCaseAction = {
                crashTimeMs = recordSession {
                    EmbraceInternalApi.internalInterface.logUnhandledJsException(
                        "name",
                        "message",
                        "type",
                        "stacktrace"
                    )
                    val handler = checkNotNull(Thread.getDefaultUncaughtExceptionHandler())
                    handler.uncaughtException(Thread.currentThread(), testException)
                }.actionTimeMs
            },
            assertAction = {
                val log = payloadStorageService.getPersistedCrashLog(PayloadType.ReactNativeCrash).getLastLog()
                assertOtelLogReceived(
                    logReceived = log,
                    expectedMessage = "",
                    expectedSeverityNumber = SeverityNumber.ERROR,
                    expectedTimeMs = crashTimeMs,
                    expectedExceptionName = testException.javaClass.canonicalName,
                    expectedExceptionMessage = checkNotNull(testException.message),
                    expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                    expectedProperties = emptyMap(),
                    expectedEmbType = "sys.android.react_native_crash",
                    expectedState = "foreground"
                )
                val exceptionInfo = LegacyExceptionInfo.ofThrowable(testException)
                val expectedExceptionCause = serializer.toJson(
                    listOf(exceptionInfo),
                    ListSerializer(LegacyExceptionInfo.serializer())
                )
                val expectedJsException = "{\"n\":\"name\",\"m\":\"message\",\"t\":\"type\",\"st\":\"stacktrace\"}"

                val message = payloadStorageService.getPersistedSession()
                val crashId = message.getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID)
                assertNotNull(crashId)
                log.attributes?.assertMatches(
                    mapOf(
                        EmbType.System.ReactNativeCrash.embAndroidReactNativeCrashJsException to expectedJsException,
                        EmbAndroidAttributes.EMB_ANDROID_CRASH_NUMBER to 1,
                        EmbType.System.Crash.embAndroidCrashExceptionCause to expectedExceptionCause,
                        LogAttributes.LOG_RECORD_UID to crashId
                    )
                )
                assertNotNull(log.attributes?.findAttributeValue(EmbAndroidAttributes.EMB_ANDROID_THREADS))
            }
        )
    }

    private fun leaveDeadSessionPart(): String {
        lateinit var userSessionId: String
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                recordSession(endInBackground = false)
                userSessionId = checkNotNull(testRule.services.sessionOrchestrator.currentUserSession()).userSessionId
                testRule.setup.getFakedWorkerExecutor(Worker.Background.PersistenceWorker).shutdown()
                testRule.services.networkConnectivityService.close()
                testRule.services.otelSdkConfig.close()
                testRule.services.workerThreadPool.close()
            },
        )
        return userSessionId
    }

    private fun FakePayloadStorageService.getPersistedSession(
        state: ProcessState = ProcessState.Foreground,
    ): Envelope<SessionPartPayload> {
        val expectedState = state.name.lowercase()
        return persistedSessionParts()
            .single { envelope ->
                val attrs = envelope.getSessionPartSpan()?.attributes
                attrs?.findAttributeValue(EmbSessionAttributes.EMB_STATE) == expectedState &&
                    attrs.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID) != null
            }
    }

    private fun Envelope<SessionPartPayload>.getCrashedId(): String {
        val crashId = checkNotNull(getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))
        assertFalse(crashId.isBlank())
        return crashId
    }

    private fun Log.assertCrash(
        crashIdFromSession: String?,
        state: String = "background",
        crashTimeMs: Long,
        hasSession: Boolean = true,
    ) {
        assertOtelLogReceived(
            logReceived = this,
            expectedMessage = "",
            expectedSeverityNumber = SeverityNumber.ERROR,
            expectedTimeMs = crashTimeMs,
            expectedExceptionName = testException.javaClass.canonicalName,
            expectedExceptionMessage = checkNotNull(testException.message),
            expectedStacktrace = testException.getSafeStackTrace()?.toList(),
            expectedProperties = emptyMap(),
            expectedEmbType = "sys.android.crash",
            expectedState = state,
            hasSession = hasSession,
        )

        val exceptionInfo = LegacyExceptionInfo.ofThrowable(testException)
        val expectedExceptionCause = serializer.toJson(
            listOf(exceptionInfo),
            ListSerializer(LegacyExceptionInfo.serializer())
        )

        attributes?.assertMatches(
            mapOf(
                EmbSessionAttributes.EMB_STATE to state,
                EmbAndroidAttributes.EMB_ANDROID_CRASH_NUMBER to 1,
                EmbType.System.Crash.embAndroidCrashExceptionCause to expectedExceptionCause,
            )
        )

        val foundCrashId = attributes?.findAttributeValue(LogAttributes.LOG_RECORD_UID)
        if (crashIdFromSession != null) {
            assertEquals(crashIdFromSession, foundCrashId)
        } else {
            assertNotNull(foundCrashId)
        }
        assertNotNull(attributes?.findAttributeValue(EmbAndroidAttributes.EMB_ANDROID_THREADS))
    }

    /**
     * The session span persisted for the given part, which is logged as a completed span once the
     * part has ended.
     */
    private fun readSessionSpanOnDisk(sessionPartId: String): SpanProto? {
        val sessionsDir = testRule.setup.sdkStorage().dir(SdkDir.TelemetryPendingSessionParts).toFile()
        val partDir = (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .singleOrNull { it.sessionPartId == sessionPartId }
            ?: return null
        val bytes = File(File(sessionsDir, partDir.dirName), "completed_spans.pb")
            .takeIf(File::isFile)
            ?.readBytes()
            ?: return null
        return SpanCollection.ADAPTER.decode(bytes).spans.lastOrNull { span ->
            span.attributes.any { it.key == "emb.type" && it.value_ == "ux.session" }
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
