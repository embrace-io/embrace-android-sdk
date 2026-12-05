@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.testcases.features

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.fixtures.fakeNativeCrashStoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkStateDataSource
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.actions.createStoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import java.io.File

@Config(shadows = [ShadowActivityManager::class])
@RunWith(RobolectricTestRunner::class)
internal class StateV2ResurrectionAndSwitchesIntegrationTest {

    private lateinit var setupInterface: EmbraceSetupInterface

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.NonIoRegWorker,
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.StateReplayWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
            setupInterface = this
        }
    }

    private val serializer = TestPlatformSerializer()
    private val fakeSymbols = mapOf("libfoo.so" to "symbol_content")
    private val symbols = createNativeSymbolsForCurrentArch(fakeSymbols)
    private val v2RemoteConfig = RemoteConfig(
        pctStateCaptureEnabledV2 = 100f,
        pctStateV2Enabled = 100f,
        pctMultiFilePersistenceEnabled = 100f,
    )

    @Test
    fun `killed process with torn tail resurrects truncated change log end seqs and stamped native crash`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        // Launch 1: start session, record state changes and an in-progress span, then simulate kill
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    val network = findDataSource<NetworkStateDataSource>()
                    val testSource = findDataSource<TestStateDataSource>()
                    clock.tick(10L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    // Leave a span still running when the process dies
                    embrace.startSpan("in-flight-at-kill")
                    clock.tick(10L)
                    testSource.onStateChange("before-kill", clock.now())
                    // Exhaust test state limit (100) so native crash marks test as stale
                    repeat(102) { i ->
                        testSource.onStateChange("flap-$i", clock.now())
                    }
                }
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                // Append a torn tail (half of a frame header + payload) to simulate kill mid-write
                val dir = checkNotNull(partDir)
                val journalFile = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                assertTrue(journalFile.isFile)
                journalFile.appendBytes(byteArrayOf(0x12, 0x20, 0x0A, 0x05, 0x01))
            },
        )

        val deadDir = checkNotNull(partDir)
        val crashData = createCrashForPart(deadDir)
        val launch2LogExporter = FakeLogRecordExporter()

        // Launch 2: resurrects the dead part and stamps its native crash from the dead journal
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            setupAction = {
                setupFakeNativeCrash(serializer, crashData)
            },
            preSdkStartAction = {
                embrace.addLogRecordExporter(launch2LogExporter)
            },
            testCaseAction = {
                // Change Launch 2's own network to None so we verify Launch 2's value does not leak onto dead crash
                findDataSource<NetworkStateDataSource>().onNetworkConnectivityStatusChanged(ConnectivityStatus.None)
            },
            assertAction = {
                val envelopes = getSessionEnvelopes(1, ProcessState.FOREGROUND)
                val resurrected = envelopes.single()
                assertEquals(deadDir.sessionPartId, resurrected.getSessionPartId())

                val changeLog = resurrected.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertEquals(Span.Status.ERROR, changeLog.status)
                assertEquals(ErrorCodeAttribute.Failure.value, changeLog.attributes?.findAttributeValue(ErrorCodeAttribute.Failure.key))
                assertEquals("true", changeLog.attributes?.findAttributeValue(StateV2Constants.ATTR_TRUNCATED))
                // Limit reached before kill is stated even without close record; no dropped_count or final_value
                assertEquals("100", changeLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_CHANGE_LIMIT}test"))
                assertNull(changeLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_DROPPED_COUNT}test"))
                assertNull(changeLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_FINAL_VALUE}test"))

                // Every change written before the kill is listed in an unbroken sequence from initial_seq up to the limit
                val initialSeq = checkNotNull(changeLog.attributes?.findAttributeValue(StateV2Constants.ATTR_INITIAL_SEQ)).toLong()
                val eventSeqs = changeLog.events.orEmpty().map {
                    checkNotNull(it.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                }
                assertEquals((initialSeq + 1L..eventSeqs.last()).toList(), eventSeqs)
                assertEquals(
                    100,
                    changeLog.events.orEmpty().count { it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}test" },
                )
                assertTrue(
                    changeLog.events.orEmpty().any {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "before-kill"
                    },
                )
                assertTrue(
                    changeLog.events.orEmpty().any {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "flap-98"
                    },
                )
                // Limit record for "test" was written on flap-99 at eventSeqs.last() + 1
                val expectedHighestSeq = eventSeqs.last() + 1L

                // In-flight span left running by dead process received highest journal seq as end_seq
                val inFlight = resurrected.data.spans.orEmpty().single { it.name == "in-flight-at-kill" }
                assertEquals(
                    expectedHighestSeq.toString(),
                    inFlight.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ),
                )

                // Native crash carries dead process's wifi (not Launch 2's none), highest seq, and stale mark for test (past limit)
                val crashLog = getSingleLogEnvelope().getLastLog()
                assertEquals(
                    expectedHighestSeq.toString(),
                    crashLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ),
                )
                val packed = checkNotNull(crashLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertTrue("Expected dead network=wifi in $packed", packed.contains("network=wifi"))
                assertFalse("Must not carry Launch 2 network=none", packed.contains("network=none"))
                assertEquals("true", crashLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}test"))
                assertNull(crashLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}network"))

                // Customer log exporter sees plain stamp, exact seq, boolean stale mark, and no replay events from dead process
                val exportedCrash = launch2LogExporter.exportedLogs.single {
                    it.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value
                }
                assertEquals(expectedHighestSeq, exportedCrash.attributes[StateV2Constants.ATTR_SEQ])
                assertEquals("wifi", exportedCrash.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals(true, exportedCrash.attributes["${StateV2Constants.PREFIX_STALE}test"])
                assertTrue(
                    "Dead process replay events are not resent on next launch",
                    launch2LogExporter.exportedLogs.none {
                        it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                            it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "before-kill"
                    },
                )
            },
        )
    }

    @Test
    fun `corrupt mid journal record is dropped with gap and no truncation mark and error tracked`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    val testSource = findDataSource<TestStateDataSource>()
                    clock.tick(5L)
                    testSource.onStateChange("first", clock.now())
                }
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                // Inject a whole corrupt Tag 2 record after the existing records, followed by a valid change with higher seq
                val dir = checkNotNull(partDir)
                val journalFile = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                val corruptRecord = byteArrayOf(0x12, 0x01, 0x0E)
                val laterChangePayload = io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecord.ADAPTER.encode(
                    io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecord(
                        change = io.embrace.android.embracesdk.internal.session.persistence.StateJournalChange(
                            seq = 99L,
                            timestamp_ms = 1692201601000L,
                            state_name = "test",
                            new_value = "after-corrupt",
                        ),
                    ),
                )
                val laterFrame = byteArrayOf(0x12, laterChangePayload.size.toByte()) + laterChangePayload
                val closePayload = io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecord.ADAPTER.encode(
                    io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecord(
                        close = io.embrace.android.embracesdk.internal.session.persistence.StateJournalClose(last_seq = 99L),
                    ),
                )
                val closeFrame = byteArrayOf(0x12, closePayload.size.toByte()) + closePayload
                journalFile.appendBytes(corruptRecord + laterFrame + closeFrame)
            },
        )

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
            },
            testCaseAction = {},
            assertAction = {
                val resurrected = getSessionEnvelopes(1, ProcessState.FOREGROUND).single()
                val cl = resurrected.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                // Corrupt record dropped, leaving a gap with no truncation mark, tracked via error handler
                assertNull(cl.attributes?.findAttributeValue(StateV2Constants.ATTR_TRUNCATED))
                assertTrue(
                    cl.events.orEmpty().any {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "after-corrupt"
                    },
                )
                assertTrue(
                    setupInterface.getFakeErrorHandler().sdkErrorMessages.any {
                        it.msg == SdkErrorType.StateJournalDecodeFail.toString()
                    },
                )
            },
        )
    }

    @Test
    fun `corrupt journal version header increments unread counter and delivers dead part without state span`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {}
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                val dir = checkNotNull(partDir)
                val journalFile = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                // Overwrite with unsupported format version 99
                journalFile.writeBytes(byteArrayOf(0x08, 99))
            },
        )

        val deadDir = checkNotNull(partDir)
        val deadPartId = deadDir.sessionPartId
        val crashData = createCrashForPart(deadDir)

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            setupAction = {
                setupFakeNativeCrash(serializer, crashData)
            },
            testCaseAction = {
                // Record a foreground session in the reading launch so applied_limit rides on its ended part
                recordSession {}
            },
            assertAction = {
                val envelopes = getSessionEnvelopes(2, ProcessState.FOREGROUND, assertOrdering = false)
                val deadEnv = envelopes.single { it.getSessionPartId() == deadPartId }
                val liveEnv = envelopes.single { it.getSessionPartId() != deadPartId }

                assertTrue(deadEnv.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                val liveSessionSpan = checkNotNull(liveEnv.getSessionPartSpan())
                assertEquals(
                    "1",
                    liveSessionSpan.attributes?.findAttributeValue("emb.private.applied_limit.state_journal_unread.drop"),
                )
                // Native crash matched to a dead part with an unreadable journal carries no state attributes
                val crashLog = getSingleLogEnvelope().getLastLog()
                assertTrue(
                    crashLog.attributes.orEmpty().none {
                        it.key?.startsWith(StateV2Constants.STATE_ATTR_STEM) == true
                    },
                )
            },
        )
    }

    @Test
    fun `partial rollout reports ast code when v2 runs`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateCaptureEnabledV2 = 100f,
                pctStateV2Enabled = 99.9f,
                pctMultiFilePersistenceEnabled = 100f,
            ),
            testCaseAction = {
                recordSession {}
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                val rollouts = env.resource?.extras?.get("pct_rollouts").orEmpty()
                assertTrue("Expected ast in pct_rollouts, was '$rollouts'", rollouts.split(";").contains("ast"))
                assertTrue(env.data.spans.orEmpty().any { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
            },
        )
    }

    @Test
    fun `partial rollout omits ast code and runs v1 when multi file persistence is off`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateCaptureEnabledV2 = 100f,
                pctStateV2Enabled = 99.9f,
                pctMultiFilePersistenceEnabled = 0f,
            ),
            testCaseAction = {
                recordSession {}
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                val rollouts = env.resource?.extras?.get("pct_rollouts").orEmpty()
                assertFalse("Expected no ast when multi-file off, was '$rollouts'", rollouts.split(";").contains("ast"))
                assertTrue(env.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                assertTrue(env.findSpansOfType(EmbType.State).isNotEmpty())
            },
        )
    }

    @Test
    fun `default config leaves v2 off and ignores reportState`() {
        val logExporter = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Ignored", clock.now())
                    embrace.logMessage("v1-log", Severity.INFO)

                    // App timed log with spoofed observed time: Embrace strips spoof & adds SDK observed time even with v2 off
                    val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger("app-v1-test")
                    logger.emit(
                        body = "v1-timed-app-log",
                        timestamp = 1_700_000_000_000_000_000L,
                        observedTimestamp = 1_700_000_000_000_000_123L,
                        attributes = {
                            setStringAttribute(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO, "777")
                        },
                    )
                }
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                assertTrue(env.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                assertTrue(env.findSpansOfType(EmbType.State).any { it.name == "emb-state-network" })
                assertNull(env.getSessionPartSpan()?.attributes?.findAttributeValue("emb.usage.report_state"))

                // No attribute under emb.app.state. anywhere in spans, span events, or logs with v2 off
                val allSpanAttrs = env.data.spans.orEmpty().flatMap { span ->
                    span.attributes.orEmpty() + span.events.orEmpty().flatMap { it.attributes.orEmpty() }
                }
                assertTrue(allSpanAttrs.none { it.key?.startsWith(StateV2Constants.STATE_ATTR_STEM) == true })

                val embraceLogs = getLogEnvelopes(1, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                assertTrue(
                    embraceLogs.all { log ->
                        log.attributes.orEmpty().none { it.key?.startsWith(StateV2Constants.STATE_ATTR_STEM) == true }
                    },
                )
                val v1Log = embraceLogs.single { it.body == "v1-log" }
                assertNotNull(v1Log.attributes?.findAttributeValue("emb.state.network"))

                val exportedV1Log = logExporter.exportedLogs.single { it.body == "v1-log" }
                assertTrue((exportedV1Log.observedTimestamp ?: 0L) > 0L)

                val timedEmbrace = embraceLogs.single { it.body == "v1-timed-app-log" }
                val observedAttr = timedEmbrace.attributes?.findAttributeValue(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO)
                assertNotNull(observedAttr)
                assertNotEquals("777", observedAttr)

                val timedCustomer = logExporter.exportedLogs.single { it.body == "v1-timed-app-log" }
                assertEquals("777", timedCustomer.attributes[StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO])
            },
        )
    }

    @Test
    fun `reading launch with v2 off delivers dead v2 part without change log and removes journal`() {
        var storage: SdkStorage? = null
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {}
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                assertNotNull(obtainSessionPartDirectory(storage))
                // Clear binary config cache so launch 2 reads the new persisted RemoteConfig
                File(checkNotNull(storage).dir(SdkDir.REMOTE_CONFIG).toFile(), "cached_config").delete()
            },
        )
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f, pctStateV2Enabled = 0f),
            testCaseAction = {},
            assertAction = {
                val env = getSessionEnvelopes(1, ProcessState.FOREGROUND).single()
                assertTrue(env.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                val sessionsFolder = checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
                assertTrue(sessionsFolder.listFiles().orEmpty().isEmpty())
            },
        )
    }

    @Test
    fun `no app id exports nothing of v2`() {
        val otelOnlyLogExporter = FakeLogRecordExporter()
        val otelOnlySpanExporter = FakeSpanExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                project = FakeProjectConfig(appId = null),
                enabledFeatures = FakeEnabledFeatureConfig(otelKotlinSdkEnabled = true),
            ),
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
            },
            preSdkStartAction = {
                embrace.addLogRecordExporter(otelOnlyLogExporter)
                embrace.addSpanExporter(otelOnlySpanExporter)
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("otel-only-log", Severity.INFO)
                }
            },
            assertAction = {
                val exportedLog = otelOnlyLogExporter.exportedLogs.single { it.body == "otel-only-log" }
                assertTrue(exportedLog.attributes.keys.none { it.startsWith(StateV2Constants.STATE_ATTR_STEM) })
                assertTrue(otelOnlyLogExporter.exportedLogs.none { it.eventName == StateV2Constants.EVENT_NAME_CHANGE })
                assertTrue(
                    otelOnlySpanExporter.exportedSpans.all { span ->
                        span.attributes.keys.none { it.startsWith(StateV2Constants.STATE_ATTR_STEM) }
                    },
                )
            },
        )
    }

    @Test
    fun `jvm crash closes journal cleanly and delivers complete non truncated change log on next launch`() {
        var storage: SdkStorage? = null
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(10L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    simulateJvmUncaughtException(RuntimeException("fatal jvm crash"))
                }
            },
            assertAction = {
                assertNotNull(obtainSessionPartDirectory(storage))
            },
        )

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {},
            assertAction = {
                val env = getSessionEnvelopes(1, ProcessState.FOREGROUND).single()
                val cl = env.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertEquals(Span.Status.UNSET, cl.status)
                assertNull(cl.attributes?.findAttributeValue(StateV2Constants.ATTR_TRUNCATED))
                assertTrue(
                    cl.events.orEmpty().any {
                        it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}network" &&
                            it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "wifi"
                    },
                )
            },
        )
    }

    @Test
    fun `stopped dead journal marks every state stale on native crash and sessionless crash carries no state`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    findDataSource<NetworkStateDataSource>().onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                }
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                val dir = checkNotNull(partDir)
                val journalFile = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                // Append a stop record frame (tag 2, len 2, field 5 len 0)
                journalFile.appendBytes(byteArrayOf(0x12, 0x02, 0x2A, 0x00))
            },
        )

        val deadDir = checkNotNull(partDir)
        val matchedCrash = createCrashForPart(deadDir)
        val sessionlessCrash = createStoredNativeCrashData(
            serializer = serializer,
            resourceFixtureName = "native_crash_1.txt",
            crashMetadata = fakeNativeCrashStoredTelemetryMetadata.copy(
                sessionPartId = "no-matching-part-id",
                userSessionId = "no-matching-usid",
            ),
        ).let { base ->
            base.copy(
                nativeCrash = base.nativeCrash.copy(
                    nativeCrashId = "sessionless-crash-id",
                    sessionPartId = "no-matching-part-id",
                    userSessionId = "no-matching-usid",
                ),
            )
        }

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            setupAction = {
                setupFakeNativeCrash(serializer, matchedCrash)
                setupFakeNativeCrash(serializer, sessionlessCrash)
            },
            testCaseAction = {},
            assertAction = {
                getSessionEnvelopes(1, ProcessState.FOREGROUND)
                val crashLogs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val matchedLog = crashLogs.single {
                    it.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) == deadDir.sessionPartId
                }
                assertEquals("true", matchedLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}network"))
                assertEquals("true", matchedLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}power"))
                assertEquals("true", matchedLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}screen-automatic"))

                val sessionlessLog = crashLogs.single { it !== matchedLog }
                assertNull(sessionlessLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertNull(sessionlessLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
            },
        )
    }

    @Test
    fun `exit record carries no state on Embrace or customer exporter`() {
        val logExporter = FakeLogRecordExporter()
        val aei = TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "details")
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            setupAction = {
                setupFakeAeiData(listOf(aei.toAeiObject()))
            },
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession {
                    findDataSource<NetworkStateDataSource>().onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                }
            },
            assertAction = {
                val exitLog = getSingleLogEnvelope().getLogOfType(EmbType.System.Exit)
                assertTrue(
                    exitLog.attributes.orEmpty().none { it.key?.startsWith(StateV2Constants.STATE_ATTR_STEM) == true },
                )
                assertTrue(
                    exitLog.attributes.orEmpty().none { it.key?.startsWith(StateV2Constants.LEGACY_STATE_ATTR_STEM) == true },
                )
                val exportedExit = logExporter.exportedLogs.single {
                    it.attributes[EmbType.System.Exit.key] == EmbType.System.Exit.value
                }
                assertTrue(exportedExit.attributes.keys.none { it.startsWith(StateV2Constants.STATE_ATTR_STEM) })
            },
        )
    }

    @Test
    fun `v1 state capture disabled disables v2 as well`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateCaptureEnabledV2 = 0f,
                pctStateV2Enabled = 100f,
                pctMultiFilePersistenceEnabled = 100f,
            ),
            testCaseAction = {
                recordSession {
                    embrace.logMessage("no-state-log", Severity.INFO)
                }
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                assertTrue(env.findSpansOfType(EmbType.State).isEmpty())
                val log = getSingleLogEnvelope().getLastLog()
                assertNull(log.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertNull(log.attributes?.findAttributeValue("emb.state.network"))
            },
        )
    }

    @Test
    fun `compat otel mode runs v1 and ignores v2 even when v2 switch is 100 percent`() {
        val compatRule = SdkIntegrationTestRule(OtelSdkMode.COMPAT) {
            EmbraceSetupInterface(
                workersToFake = listOf(Worker.Background.NonIoRegWorker),
            ).apply {
                getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            }
        }
        compatRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                recordSession {
                    embrace.logMessage("compat-log", Severity.INFO)
                }
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                assertTrue(env.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                assertTrue(env.findSpansOfType(EmbType.State).any { it.name == "emb-state-network" })
                val log = getSingleLogEnvelope().getLastLog()
                assertNull(log.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertNotNull(log.attributes?.findAttributeValue("emb.state.network"))
            },
        )
    }

    @Test
    fun `folder named state_journal pb is treated as absent without incrementing unread counter`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {}
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                val dir = checkNotNull(partDir)
                val journalPath = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                assertTrue(journalPath.delete())
                assertTrue(journalPath.mkdir())
            },
        )

        val deadPartId = checkNotNull(partDir).sessionPartId

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                recordSession {}
            },
            assertAction = {
                val envelopes = getSessionEnvelopes(2, ProcessState.FOREGROUND, assertOrdering = false)
                val deadEnv = envelopes.single { it.getSessionPartId() == deadPartId }
                val liveEnv = envelopes.single { it.getSessionPartId() != deadPartId }

                assertTrue(deadEnv.data.spans.orEmpty().none { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
                val liveSessionSpan = checkNotNull(liveEnv.getSessionPartSpan())
                assertNull(
                    liveSessionSpan.attributes?.findAttributeValue("emb.private.applied_limit.state_journal_unread.drop"),
                )
            },
        )
    }

    @Test
    fun `native crash omits stale mark for zero-limit unlisted state and preserves dead journal state order`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null
        val launch1LogExporter = FakeLogRecordExporter()
        var liveLogStateOrder: List<String> = emptyList()

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            preSdkStartAction = {
                embrace.addLogRecordExporter(launch1LogExporter)
            },
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                val args = findDataSource<TestStateDataSource>().instrumentationArgs
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(10L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    embrace.logMessage("live-before-zero-limit-kill", Severity.INFO)
                    // Register a zero-limit state after the part opened so its first value is refused (limit record only, never listed)
                    testRule.services.instrumentationRegistry.add { ZeroLimitStateDataSource(args) }
                }
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                val liveLog = launch1LogExporter.exportedLogs.single { it.body == "live-before-zero-limit-kill" }
                liveLogStateOrder = liveLog.attributes.keys
                    .filter { it.startsWith(StateV2Constants.PREFIX_VALUE) }
                    .map { it.removePrefix(StateV2Constants.PREFIX_VALUE) }
            },
        )

        val deadDir = checkNotNull(partDir)
        val crashData = createCrashForPart(deadDir)
        val logExporter = FakeLogRecordExporter()

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            setupAction = {
                setupFakeNativeCrash(serializer, crashData)
            },
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {},
            assertAction = {
                val resurrected = getSessionEnvelopes(1, ProcessState.FOREGROUND).single()
                val changeLog = resurrected.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertEquals("0", changeLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_CHANGE_LIMIT}zero-limit"))

                val crashLog = getSingleLogEnvelope().getLastLog()
                val packed = checkNotNull(crashLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertTrue(packed.contains("network=wifi"))
                assertFalse("Unlisted state must not appear in packed stamp: $packed", packed.contains("zero-limit"))
                assertNull(crashLog.attributes?.findAttributeValue("${StateV2Constants.PREFIX_STALE}zero-limit"))

                // Crash log's packed order matches the live log emitted in the dead process before the kill
                val actualOrder = packed.split(";").map { entry ->
                    val sep = entry.indexOfFirst { it == '=' || it == '~' }
                    entry.substring(0, sep)
                }
                assertTrue(liveLogStateOrder.isNotEmpty())
                assertEquals(liveLogStateOrder, actualOrder)

                val exportedCrash = logExporter.exportedLogs.single {
                    it.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value
                }
                assertNull(exportedCrash.attributes["${StateV2Constants.PREFIX_VALUE}zero-limit"])
                assertNull(exportedCrash.attributes["${StateV2Constants.PREFIX_STALE}zero-limit"])
            },
        )
    }

    @Test
    fun `corrupt close limit or stop record is dropped cleanly and empty crash part id receives no stamp`() {
        var storage: SdkStorage? = null
        var partDir: SessionPartDirectory? = null

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            testCaseAction = {
                storage = testSdkStorage(testRule.services.appContext)
                recordSession(isBackgroundActivityEnabled = true, endInBackground = false) {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(10L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                }
                shutdownSdkWithIncompleteSession()
            },
            assertAction = {
                partDir = obtainSessionPartDirectory(storage)
                val dir = checkNotNull(partDir)
                val journalFile = File(
                    File(checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile(), dir.dirName),
                    "state_journal.pb",
                )
                // Append corrupt Tag-2 records in place of limit, stop, and close records
                val corruptRecord = byteArrayOf(0x12, 0x01, 0x0E)
                journalFile.appendBytes(corruptRecord + corruptRecord + corruptRecord)
            },
        )

        val deadDir = checkNotNull(partDir)
        val matchingCrash = createCrashForPart(deadDir)
        val emptyPartIdCrash = createStoredNativeCrashData(
            serializer = serializer,
            resourceFixtureName = "native_crash_1.txt",
            crashMetadata = fakeNativeCrashStoredTelemetryMetadata.copy(
                uuid = "empty-part-id-crash",
                sessionPartId = "",
                userSessionId = deadDir.userSessionId,
            ),
        ).let { base ->
            base.copy(
                nativeCrash = base.nativeCrash.copy(
                    nativeCrashId = "empty-part-id-crash",
                    sessionPartId = "",
                    userSessionId = deadDir.userSessionId,
                ),
            )
        }

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
                symbols = symbols,
            ),
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
                setupFakeNativeCrash(serializer, matchingCrash)
                setupFakeNativeCrash(serializer, emptyPartIdCrash)
            },
            testCaseAction = {},
            assertAction = {
                val resurrected = getSessionEnvelopes(1, ProcessState.FOREGROUND).single()
                val changeLog = resurrected.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                // Dropped close -> truncated error span, no counts/final values; dropped limit -> no limit attribute
                assertEquals(Span.Status.ERROR, changeLog.status)
                assertEquals("true", changeLog.attributes?.findAttributeValue(StateV2Constants.ATTR_TRUNCATED))
                assertTrue(
                    changeLog.attributes.orEmpty().none {
                        it.key?.startsWith(StateV2Constants.PREFIX_CHANGE_LIMIT) == true ||
                            it.key == StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT ||
                            it.key?.startsWith(StateV2Constants.PREFIX_DROPPED_COUNT) == true ||
                            it.key?.startsWith(StateV2Constants.PREFIX_FINAL_VALUE) == true
                    },
                )
                assertTrue(
                    setupInterface.getFakeErrorHandler().sdkErrorMessages.any {
                        it.msg == SdkErrorType.StateJournalDecodeFail.toString()
                    },
                )

                val crashLogs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val matchedLog = crashLogs.single {
                    it.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) == deadDir.sessionPartId
                }
                // Dropped stop/limit records leave no stale marks on the matched native crash
                assertTrue(
                    checkNotNull(matchedLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("network=wifi"),
                )
                assertTrue(
                    matchedLog.attributes.orEmpty().none {
                        it.key?.startsWith(StateV2Constants.PREFIX_STALE) == true
                    },
                )

                // Native crash with empty part ID matches no dead part and gets no state attributes
                val emptyPartLog = crashLogs.single { it !== matchedLog }
                assertTrue(
                    emptyPartLog.attributes.orEmpty().none {
                        it.key?.startsWith(StateV2Constants.STATE_ATTR_STEM) == true
                    },
                )
            },
        )
    }

    private class ZeroLimitState(value: String) : io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State<String>(
        value,
        "zero-limit",
    )

    private class ZeroLimitStateDataSource(
        args: io.embrace.android.embracesdk.internal.arch.InstrumentationArgs,
    ) : io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource<String>(
        args = args,
        stateTypeFactory = ::ZeroLimitState,
        defaultValue = "init",
        maxTransitions = 0,
    )

    private fun shutdownSdkWithIncompleteSession() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).shutdown()
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
    }

    private fun obtainSessionPartDirectory(storage: SdkStorage?): SessionPartDirectory {
        val dir = checkNotNull(storage).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        val folders = dir.listFiles().orEmpty()
        assertEquals(1, folders.size)
        return checkNotNull(SessionPartDirectory.fromDirName(folders.single().name))
    }

    private fun createCrashForPart(dir: SessionPartDirectory): StoredNativeCrashData = createStoredNativeCrashData(
        serializer = serializer,
        resourceFixtureName = "native_crash_1.txt",
        crashMetadata = fakeNativeCrashStoredTelemetryMetadata.copy(
            sessionPartId = dir.sessionPartId,
            userSessionId = dir.userSessionId,
        ),
    ).let { base ->
        base.copy(
            nativeCrash = base.nativeCrash.copy(
                sessionPartId = dir.sessionPartId,
                userSessionId = dir.userSessionId,
            ),
        )
    }
}
