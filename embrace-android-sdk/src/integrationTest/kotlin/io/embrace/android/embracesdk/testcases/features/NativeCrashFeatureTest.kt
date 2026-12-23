@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeJniDelegate
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.fakeEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeEnvelopeResource
import io.embrace.android.embracesdk.fakes.fakeLaterEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeLaterEnvelopeResource
import io.embrace.android.embracesdk.internal.arch.attrs.isEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.attrs.toEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.actions.createStoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Test cases that confirm the JVM layer of native crash reporting behaves as expected. The test cases work
 * by writing empty files to the directory that contains native crash reports. A JniDelegate fake is supplied that
 * returns valid NativeCrashData objects.
 *
 * The C/C++ layer is covered by an instrumentation test that checks a struct can be written to disk then deserialized into JSON.
 * embrace-android-sdk/src/androidTest/java/io/embrace/android/embracesdk/ndk/serializer/FileWriterTestSuite.kt
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class NativeCrashFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val BASE_TIME_MS = 169000000000L
    }

    private val serializer = TestPlatformSerializer()
    private val fakeSymbols = mapOf("libfoo.so" to "symbol_content")

    private val config = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(
            nativeCrashCapture = true,
        ),
        symbols = createNativeSymbolsForCurrentArch(fakeSymbols)
    )

    private val disabledConfig = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(
            nativeCrashCapture = false,
        )
    )

    private val sessionMetadata = StoredTelemetryMetadata(
        timestamp = BASE_TIME_MS,
        uuid = "30690ad1-6b87-4e08-b72c-7deca14451d8",
        processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.Session,
        complete = false,
        payloadType = PayloadType.Session,
        userSessionId = "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1",
        sessionPartId = "EB96C6A8AF09449A8547C7703CE6BDAE",
    )
    private val sessionMetadata2 = StoredTelemetryMetadata(
        timestamp = BASE_TIME_MS + 10_000L,
        uuid = "aa690ad1-6b87-4e08-b72c-7deca14451d8",
        processIdentifier = "aa15ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.Session,
        complete = false,
        payloadType = PayloadType.Session,
        userSessionId = "b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2",
        sessionPartId = "A0A0C6A8AF09449A8547C7703CE6BDAE",
    )
    private val crashMetadata = StoredTelemetryMetadata(
        timestamp = sessionMetadata.timestamp + 1_000L,
        uuid = "EB96C6A8AF09449A8547C7703CE6BDAE",
        processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.Crash,
        complete = false,
        payloadType = PayloadType.NativeCrash,
    )
    private val crashMetadata2 = StoredTelemetryMetadata(
        timestamp = sessionMetadata2.timestamp + 1_000L,
        uuid = "A0A0C6A8AF09449A8547C7703CE6BDAE",
        processIdentifier = "aa15ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.Crash,
        complete = false,
        payloadType = PayloadType.NativeCrash,
    )
    private val crashData = createStoredNativeCrashData(
        serializer = serializer,
        resourceFixtureName = "native_crash_1.txt",
        crashMetadata = crashMetadata,
        sessionMetadata = sessionMetadata,
    )
    private val crashData2 = createStoredNativeCrashData(
        serializer = serializer,
        resourceFixtureName = "native_crash_2.txt",
        crashMetadata = crashMetadata2,
        sessionMetadata = sessionMetadata2,
        envelopeResource = fakeLaterEnvelopeResource,
        envelopeMetadata = fakeLaterEnvelopeMetadata
    )

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(
            fakeStorageLayer = true,
            workersToFake = listOf(Worker.Background.IoRegWorker),
        ).apply {
            getFakeErrorHandler().throwOnSdkError = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
        }
    }

    @Test
    fun `native crash with foreground session`() {
        val newSessionProperty = "new-session-prop"
        lateinit var ioWorker: BlockingScheduledExecutorService
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
                ioWorker.blockingMode = true
                setupPermanentUserSessionProperties(mapOf(newSessionProperty to "foo"))
                setupCachedDataFromNativeCrash(
                    crashData = crashData
                )
                setupFakeNativeCrash(serializer, crashData)
            },
            testCaseAction = {
                embrace.trackExperiment(id = "current-exp", startedAtMs = clock.now())
                ioWorker.blockingMode = false
                ioWorker.runCurrentlyBlocked()
            },
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    assertDeadPartResurrected(crashData)
                }
                val envelope = getSingleLogEnvelope()
                with(envelope) {
                    assertEquals(fakeEnvelopeResource, resource)
                    assertEquals(fakeEnvelopeMetadata, metadata)
                }
                val log = envelope.getLogOfType(EmbType.System.NativeCrash)
                assertNativeCrashSent(log, crashData, fakeSymbols)
                assertEquals(1, log.attributes?.filter { it.key?.isEmbraceAttributeName() == true }?.size)
                assertEquals(0, log.attributes?.filter { it.key == newSessionProperty.toEmbraceAttributeName() }?.size)
                assertEquals(0, log.attributes?.filter { it.key == "emb.state.test" }?.size)

                // experiments on the current app instance should not be sent in a native crash that happened in a previous app instance.
                assertNull(log.attributes?.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            }
        )
    }

    @Test
    fun `native crash carries the experiment records of the dead process`() {
        val deadProcessExperiments = "e:dead-exp:variant-z:168000000000"
        val seededCrashData = crashData.withExperimentsOnDeadSessionPartSpan(deadProcessExperiments)
        lateinit var ioWorker: BlockingScheduledExecutorService
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
                ioWorker.blockingMode = true
                setupCachedDataFromNativeCrash(
                    crashData = seededCrashData
                )
                setupFakeNativeCrash(serializer, seededCrashData)
            },
            testCaseAction = {
                ioWorker.blockingMode = false
                ioWorker.runCurrentlyBlocked()
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
                assertEquals(
                    deadProcessExperiments,
                    log.attributes?.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS),
                )
            }
        )
    }

    @Test
    fun `native crash with session ID but no matching session`() {
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                val modifiedCrashData = crashData.copy(sessionMetadata = null, partEnvelope = null)
                setupCachedDataFromNativeCrash(
                    crashData = modifiedCrashData
                )
                setupFakeNativeCrash(serializer, modifiedCrashData)
            },
            testCaseAction = {
                recordSession()
                clock.tick(2000L)
            },
            assertAction = {
                val nativeCrash = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
                assertNativeCrashSent(nativeCrash, crashData, fakeSymbols)
            }
        )
    }

    @Test
    fun `native crash written outside a session part is sent with empty session ids`() {
        val missingId = "null"
        val sessionlessCrashData = crashData.copy(
            sessionMetadata = null,
            partEnvelope = null,
            nativeCrash = crashData.nativeCrash.copy(sessionPartId = missingId, userSessionId = missingId),
        )
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = sessionlessCrashData)
                setupFakeNativeCrash(serializer, sessionlessCrashData)
            },
            testCaseAction = {
                recordSession()
                clock.tick(2000L)
            },
            assertAction = {
                // the native layer writes a missing id as a marker, which is no id at all
                val envelope = getSingleLogEnvelope()
                val attrs = checkNotNull(envelope.getLogOfType(EmbType.System.NativeCrash).attributes)
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                // the dead process's envelope is found under the same empty ids it was cached with
                val expectedCrashEnvelope = checkNotNull(sessionlessCrashData.cachedCrashEnvelope)
                assertEquals(expectedCrashEnvelope.resource, envelope.resource)
                assertEquals(expectedCrashEnvelope.metadata, envelope.metadata)
            }
        )
    }

    @Test
    fun `session with native crash ID but no matching crash`() {
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = crashData)
            },
            testCaseAction = {},
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    assertDeadPartResurrected(null)
                }
                assertNoNativeCrashSent(crashData)
            }
        )
    }

    @Test
    fun `multiple native crashes can be associated with multiple sessions`() {
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = crashData)
                setupCachedDataFromNativeCrash(crashData = crashData2)
                setupFakeNativeCrash(serializer, crashData)
                setupFakeNativeCrash(serializer, crashData2)
            },
            testCaseAction = {},
            assertAction = {
                val sessionEnvelopes = getSessionEnvelopes(expectedSize = 2, assertOrdering = false)
                val logEnvelopes = getLogEnvelopes(expectedSize = 2, logsOrderedByTimestamp = false)
                val expectedCrashEnvelope = checkNotNull(crashData.cachedCrashEnvelope)

                // crashes sent
                val crashEnvelope1 = logEnvelopes.single { findMatchingSessionPartId(it, crashData) }
                with(crashEnvelope1) {
                    assertEquals(expectedCrashEnvelope.resource, resource)
                    assertEquals(expectedCrashEnvelope.metadata, metadata)
                }

                val crashEnvelope2 = logEnvelopes.single { findMatchingSessionPartId(it, crashData2) }
                with(crashEnvelope2) {
                    assertEquals(fakeLaterEnvelopeResource, resource)
                    assertEquals(fakeLaterEnvelopeMetadata, metadata)
                }

                val log1 = crashEnvelope1.getLogOfType(EmbType.System.NativeCrash)
                val log2 = crashEnvelope2.getLogOfType(EmbType.System.NativeCrash)

                assertNativeCrashSent(log1, crashData, fakeSymbols)
                assertNativeCrashSent(log2, crashData2, fakeSymbols)

                // sessions updated to include crash IDs
                val session1 = sessionEnvelopes.single { it.getSessionPartId() == crashData.nativeCrash.sessionPartId }
                session1.assertDeadPartResurrected(crashData)

                // sessions updated to include crash IDs
                val session2 = sessionEnvelopes.single { it.getSessionPartId() == crashData2.nativeCrash.sessionPartId }
                session2.assertDeadPartResurrected(crashData2)
            }
        )
    }

    @Test
    fun `native crash tombstone not processed and sent if ndk disabled`() {
        testRule.runTest(
            instrumentedConfig = disabledConfig,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = crashData)
                setupFakeNativeCrash(serializer, crashData)
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("test")
                }
            },
            assertAction = {
                assertEquals(2, getSessionEnvelopes(expectedSize = 2, assertOrdering = false).size)
                assertNotNull(getSingleLogEnvelope().getLogOfType(EmbType.System.Log))
            }
        )
    }

    @Test
    fun `native crash that fails to load at JNI layer`() {
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = crashData)
                setupFakeNativeCrash(serializer, crashData)

                // simulate JNI call failing to load struct
                fakeJniDelegate.addCrashRaw(crashData.getCrashFile(sdkStorage()).absolutePath, null)
            },
            testCaseAction = {},
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    assertDeadPartResurrected(null)
                }
                assertNoNativeCrashSent(crashData)
            }
        )
    }

    @Test
    fun `native crash that fails to deserialize at JVM layer`() {
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                setupCachedDataFromNativeCrash(crashData = crashData)
                setupFakeNativeCrash(serializer, crashData)

                // simulate bad JSON
                fakeJniDelegate.addCrashRaw(crashData.getCrashFile(sdkStorage()).absolutePath, "{")
            },
            testCaseAction = {},
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    assertDeadPartResurrected(null)
                }
                assertNoNativeCrashSent(crashData)
            }
        )
    }

    @Test
    fun `session ids and crash path properly set up when background activity enabled`() {
        checkNativeMetadata(true)
    }

    @Test
    fun `session ids and crash path properly set up when background activity disabled`() {
        checkNativeMetadata(false)
    }

    @Test
    fun `persisted metadata for a native crash when background activity is disabled before the first session part is correct`() {
        lateinit var jniDelegate: FakeJniDelegate
        lateinit var ioWorker: BlockingScheduledExecutorService
        var userSessionIdBeforePart: String? = null
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                jniDelegate = fakeJniDelegate
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
            },
            testCaseAction = {
                ioWorker.runCurrentlyBlocked()
                userSessionIdBeforePart = embrace.currentUserSessionId
            },
            assertAction = {
                assertEquals("", userSessionIdBeforePart)
                assertEquals("null", jniDelegate.userSessionId)
                assertEquals("null", jniDelegate.sessionPartId)
            }
        )
    }

    @Test
    fun `persisted metadata for a native crash when background activity is disabled carries no user session id outside a part`() {
        lateinit var jniDelegate: FakeJniDelegate
        lateinit var ioWorker: BlockingScheduledExecutorService
        var userSessionIdInBackground: String? = null
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                jniDelegate = fakeJniDelegate
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
            },
            testCaseAction = {
                ioWorker.runCurrentlyBlocked()
                recordSession()
                userSessionIdInBackground = embrace.currentUserSessionId
                ioWorker.runCurrentlyBlocked()
            },
            assertAction = {
                // the user session outlives its part, but a crash outside a part belongs to no user session
                assertEquals(getSingleSessionEnvelope().getUserSessionId(), userSessionIdInBackground)
                assertEquals("null", jniDelegate.userSessionId)
                assertEquals("null", jniDelegate.sessionPartId)
            }
        )
    }

    @Test
    fun `persisted metadata for a native crash when background activity is disabled when there is no user session is correct`() {
        lateinit var jniDelegate: FakeJniDelegate
        lateinit var ioWorker: BlockingScheduledExecutorService
        testRule.runTest(
            instrumentedConfig = config,
            setupAction = {
                jniDelegate = fakeJniDelegate
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
            },
            testCaseAction = {
                ioWorker.runCurrentlyBlocked()
                recordSession()
                embrace.endUserSession()
                ioWorker.runCurrentlyBlocked()
            },
            assertAction = {
                assertEquals("null", jniDelegate.userSessionId)
                assertEquals("null", jniDelegate.sessionPartId)
            }
        )
    }

    private fun checkNativeMetadata(backgroundActivityEnabled: Boolean) {
        lateinit var jniDelegate: FakeJniDelegate
        lateinit var ioWorker: BlockingScheduledExecutorService
        val sessions: MutableList<String?> = mutableListOf()
        val nativeSessionMetadata: MutableList<Pair<String?, String?>> = mutableListOf()
        testRule.runTest(
            instrumentedConfig = config.copy(
                enabledFeatures = FakeEnabledFeatureConfig(
                    nativeCrashCapture = true,
                    bgActivityCapture = backgroundActivityEnabled
                )
            ),
            setupAction = {
                jniDelegate = fakeJniDelegate
                ioWorker = getFakedWorkerExecutor(Worker.Background.IoRegWorker)
                ioWorker.blockingMode = true
            },
            testCaseAction = {
                ioWorker.runCurrentlyBlocked()
                jniDelegate.persistMetadata(embrace.currentUserSessionId, sessions, nativeSessionMetadata)
                recordSession {
                    jniDelegate.persistMetadata(embrace.currentUserSessionId, sessions, nativeSessionMetadata)
                }
                jniDelegate.persistMetadata(embrace.currentUserSessionId, sessions, nativeSessionMetadata)
                recordSession {
                    jniDelegate.persistMetadata(embrace.currentUserSessionId, sessions, nativeSessionMetadata)
                }
            },
            assertAction = {
                repeat(3) { i ->
                    with(nativeSessionMetadata[i]) {
                        assertEquals("sessions: $sessions, nativeMetadata: $nativeSessionMetadata", sessions[i], first)
                        assertNotNull(second)
                    }
                }
            }
        )
    }

    private fun FakeJniDelegate.persistMetadata(
        currentSessionId: String?,
        sessions: MutableList<String?>,
        nativeSessionMetadata: MutableList<Pair<String?, String?>>,
    ) {
        val userSessionId = if (currentSessionId.isNullOrBlank()) {
            "null"
        } else {
            currentSessionId
        }
        sessions.add(userSessionId)
        nativeSessionMetadata.add(Pair(userSessionId, reportPath))
    }

    private fun findMatchingSessionPartId(it: Envelope<LogPayload>, data: StoredNativeCrashData): Boolean {
        return it.getLogOfType(EmbType.System.NativeCrash).attributes
            ?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) == data.nativeCrash.sessionPartId
    }

    private fun EmbracePayloadAssertionInterface.assertNoNativeCrashSent(
        crashData: StoredNativeCrashData,
    ) {
        assertEquals(0, getLogEnvelopes(0).size)
        assertNativeCrashDoesNotExist(crashData)
    }

    /**
     * Returns a copy of the cached data whose dead session part span carries the given serialized experiment
     */
    private fun StoredNativeCrashData.withExperimentsOnDeadSessionPartSpan(records: String): StoredNativeCrashData {
        val envelope = checkNotNull(partEnvelope)
        return copy(
            partEnvelope = envelope.copy(
                data = envelope.data.copy(
                    spanSnapshots = envelope.data.spanSnapshots?.map { span ->
                        if (span.name == "emb-session") {
                            span.copy(
                                attributes = span.attributes?.plus(Attribute(EmbCommonAttributes.EMB_EXPERIMENTS, records)),
                            )
                        } else {
                            span
                        }
                    },
                ),
            ),
        )
    }
}
