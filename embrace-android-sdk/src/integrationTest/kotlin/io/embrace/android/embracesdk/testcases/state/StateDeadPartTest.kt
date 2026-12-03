package io.embrace.android.embracesdk.testcases.state

import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.findChangeLogOrNull
import io.embrace.android.embracesdk.testframework.assertions.listedSequences
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * What the launch after a process died delivers of the state the dead process had recorded.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateDeadPartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.StateReplayWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
        }
    }

    @Test
    fun `resurrected part gets a truncated state span and end sequence numbers on open spans`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written-1", clock.now())
            checkNotNull(embrace.startSpan("left-running"))
            findDataSource<WideLimitStateDataSource>().onStateChange("written-2", clock.now())
            checkNotNull(embrace.startSpan("started-last"))
            persistAfterOneInterval()

            // from here nothing reaches the device, as when the process is killed with writes still waiting
            testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
            findDataSource<TestStateDataSource>().onStateChange("never-written", clock.now())
        }
        relaunch {
            val envelope = getSessionEnvelopes(1).single()
            val changeLog = envelope.findChangeLog()

            assertEquals(listOf("written-1"), changeLog.listedValuesOf("test"))
            assertEquals(listOf("written-2"), changeLog.listedValuesOf("test-wide"))
            assertEquals("true", changeLog.attribute("emb.app.state.truncated"))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attribute("emb.error_code"))
            // what is there is an unbroken run from where the part opened
            val initial = checkNotNull(changeLog.attribute("emb.app.state.initial_seq")).toLong()
            assertEquals((1..changeLog.listedSequences().size).map { initial + it }, changeLog.listedSequences())
            assertTrue(checkNotNull(changeLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.final_") })

            val highest = changeLog.listedSequences().last().toString()
            assertEquals(highest, envelope.findSpanByName("left-running").attribute("emb.app.state.end_seq"))
            assertEquals(highest, envelope.findSessionPartSpan().attribute("emb.app.state.end_seq"))
            // nothing is known to have changed under a span that started at that number
            assertEquals(highest, envelope.findSpanByName("started-last").attribute("emb.app.state.seq"))
            assertNull(envelope.findSpanByName("started-last").attribute("emb.app.state.end_seq"))
        }
    }

    @Test
    fun `jvm crash produces a complete state span on the next launch`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    findDataSource<TestStateDataSource>().onStateChange("before-crash", clock.now())
                    simulateJvmUncaughtException(IllegalStateException("crash"))
                }
            },
        )
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("before-crash"), changeLog.listedValuesOf("test"))
            assertNull(changeLog.attribute("emb.app.state.truncated"))
            assertEquals(Span.Status.UNSET, changeLog.status)
        }
    }

    @Test
    fun `garbled journal record goes missing from the state span without a trace on it`() {
        val appLogs = FakeLogRecordExporter()
        lateinit var stampedUnderLostChange: Map<String, Any>
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession(endInBackground = false) {
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("before-the-gap", clock.now())
                    test.onStateChange("the-lost-record", clock.now())
                    embrace.logInfo("under-the-lost-change")
                    // the log is handed to the app on a thread of its own
                    stampedUnderLostChange = returnIfConditionMet(
                        desiredValueSupplier = { appLogs.exportedLogs.toList().single { it.body == "under-the-lost-change" }.attributes },
                        waitTimeMs = WAIT_MS,
                        dataProvider = { appLogs.exportedLogs.toList() },
                        condition = { logs -> logs.any { it.body == "under-the-lost-change" } },
                    )
                    test.onStateChange("after-the-gap", clock.now())
                    simulateJvmUncaughtException(IllegalStateException("crash"))
                }
            },
        )
        lateinit var sdkErrors: FakeErrorHandler
        relaunch(
            setupAction = {
                sdkErrors = getFakeErrorHandler().apply { throwOnSdkError = false }
                journalFiles().single().garbleRecordHolding("the-lost-record")
            },
        ) {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("before-the-gap", "after-the-gap"), changeLog.listedValuesOf("test"))
            val (before, after) = changeLog.events.orEmpty()
                .filter { it.name == "emb-state-test" }
                .map { checkNotNull(it.attribute("emb.app.state.seq")).toLong() }
                .takeLast(2)
            assertEquals(before + 2, after)
            // a log made under the lost change holds the value that change gave, under the number the span skips
            assertEquals("the-lost-record", stampedUnderLostChange["emb.app.state.value.test"])
            assertEquals(before + 1, stampedUnderLostChange["emb.app.state.seq"])

            // the span says how the part opened and nothing else: no limit, no count of what is left out, no sign that
            // it is incomplete. This fails once a state span says that a record of its journal was passed over.
            assertEquals(Span.Status.UNSET, changeLog.status)
            assertNull(changeLog.attribute("emb.error_code"))
            val beyondTheOpening = checkNotNull(changeLog.attributes).map { it.key.orEmpty() }.filter { key ->
                key.startsWith("emb.app.state.") && OPENING_KEY_PREFIXES.none(key::startsWith)
            }
            assertEquals(emptyList<String>(), beyondTheOpening)
            // the only trace of it is in the SDK's own error telemetry
            assertEquals(listOf(SdkErrorType.StateJournalRecordUndecodable.toString()), sdkErrors.sdkErrorMessages.map { it.msg })
        }
    }

    @Test
    fun `killed part with a garbled journal record keeps its other changes, its end numbers and an unmarked crash log`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CONFIG) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            val test = findDataSource<TestStateDataSource>()
            test.onStateChange("kept-1", clock.now())
            checkNotNull(embrace.startSpan("left-running"))
            test.onStateChange("the-lost-record", clock.now())
            test.onStateChange("kept-2", clock.now())
            persistAfterOneInterval()
        }
        val crash = nativeCrashOf(deadPart.sessionPartId, deadPart.userSessionId)
        lateinit var sdkErrors: FakeErrorHandler
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            setupAction = {
                sdkErrors = getFakeErrorHandler().apply { throwOnSdkError = false }
                journalFiles().single().garbleRecordHolding("the-lost-record")
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("of-the-new-process")
                }
            },
        ) {
            val dead = getSessionEnvelopes(2).first()
            val changeLog = dead.findChangeLog()
            assertEquals(listOf("kept-1", "kept-2"), changeLog.listedValuesOf("test"))
            // cut short by the kill, which is the only thing its mark says
            assertEquals("true", changeLog.attribute("emb.app.state.truncated"))
            val highest = changeLog.listedSequences().last().toString()
            assertEquals(highest, dead.findSpanByName("left-running").attribute("emb.app.state.end_seq"))

            val crashLog = nativeCrashLogOf(getLogEnvelopes(2))
            assertEquals("kept-2", crashLog.packedValues()["test"])
            assertEquals(highest, crashLog.attribute("emb.app.state.seq"))
            assertTrue(checkNotNull(crashLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.stale.") })
            assertEquals(listOf(SdkErrorType.StateJournalRecordUndecodable.toString()), sdkErrors.sdkErrorMessages.map { it.msg })
        }
    }

    @Test
    fun `crash log of a dead part that records no process names none and still travels with that part's envelope`() {
        val part = plantedPart()
        testRule.runTest(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = {
                plantDeadPart(
                    part = part,
                    ended = listOf(sessionPartSpan(part, PLANTED_SPAN_ID, processIdentifier = null, ended = true)),
                    journal = listOf(openingOf(processIdentifier = ""), changeOf(41, "planted-value")),
                )
                val crash = nativeCrashOf(part.sessionPartId, part.userSessionId)
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("of-the-new-process")
                }
            },
            assertAction = {
                val logEnvelopes = getLogEnvelopes(2)
                val crashLog = nativeCrashLogOf(logEnvelopes)
                assertNull(crashLog.attribute("emb.process_identifier"))
                assertEquals("planted-value", crashLog.packedValues()["planted"])
                assertEquals("41", crashLog.attribute("emb.app.state.seq"))
                // the envelope is the dead part's own, kept beside its spans, and not this launch's
                val crashEnvelope = logEnvelopes.single { envelope -> envelope.data.logs.orEmpty().any { it === crashLog } }
                assertEquals(PLANTED_APP_VERSION, crashEnvelope.resource?.appVersion)

                // and the part itself is delivered, with what its journal lists
                val dead = getSessionEnvelopes(2).first()
                assertEquals(listOf("planted-value"), dead.findChangeLog().listedValuesOf("planted"))
            },
        )
    }

    @Test
    fun `crash log of a dead part with no journal that records no process names none and has no state`() {
        val part = plantedPart()
        testRule.runTest(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = {
                plantDeadPart(
                    part = part,
                    ended = listOf(sessionPartSpan(part, PLANTED_SPAN_ID, processIdentifier = null, ended = true)),
                    journal = emptyList(),
                )
                val crash = nativeCrashOf(part.sessionPartId, part.userSessionId)
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("of-the-new-process")
                }
            },
            assertAction = {
                val logEnvelopes = getLogEnvelopes(2)
                val crashLog = nativeCrashLogOf(logEnvelopes)
                assertNull(crashLog.attribute("emb.process_identifier"))
                assertTrue(checkNotNull(crashLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.") })
                val crashEnvelope = logEnvelopes.single { envelope -> envelope.data.logs.orEmpty().any { it === crashLog } }
                assertEquals(PLANTED_APP_VERSION, crashEnvelope.resource?.appVersion)
                assertNull(getSessionEnvelopes(2).first().findChangeLogOrNull())
            },
        )
    }

    @Test
    fun `crash is not given the state of a dead part with an unnamed session span`() {
        val part = plantedPart()
        testRule.runTest(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = {
                val unnamed = sessionPartSpan(part, PLANTED_SPAN_ID, PLANTED_PROCESS, ended = false)
                plantDeadPart(
                    part = part,
                    ended = emptyList(),
                    running = listOf(
                        unnamed.copy(attributes = unnamed.attributes.orEmpty().filterNot { it.key == "emb.session_part_id" }),
                        unnamed.copy(spanId = OTHER_PLANTED_SPAN_ID, name = "left-running", attributes = emptyList()),
                    ),
                    journal = listOf(openingOf(PLANTED_PROCESS), changeOf(41, "planted-value")),
                )
                val crash = nativeCrashOf(part.sessionPartId, part.userSessionId)
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("of-the-new-process")
                }
            },
            assertAction = {
                // the journal is read: an unfinished span of the dead part gets its end number from it
                val dead = getSessionEnvelopes(2).first()
                assertEquals("41", dead.findSpanByName("left-running").attribute("emb.app.state.end_seq"))
                assertNull(dead.findChangeLogOrNull())
                // the crash names the part by an id the part's span does not carry, so it goes out with no state
                val crashLog = nativeCrashLogOf(getLogEnvelopes(2))
                assertTrue(checkNotNull(crashLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.") })
            },
        )
    }

    @Test
    fun `dead part holding a finished and an unfinished session span is dropped and its crash log still gets its state`() {
        val part = plantedPart()
        testRule.runTest(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = {
                // deleting a part that cannot be completed is reported as an SDK error, which is not what is under test
                getFakeErrorHandler().throwOnSdkError = false
                plantDeadPart(
                    part = part,
                    ended = listOf(sessionPartSpan(part, PLANTED_SPAN_ID, PLANTED_PROCESS, ended = true)),
                    running = listOf(sessionPartSpan(part, OTHER_PLANTED_SPAN_ID, PLANTED_PROCESS, ended = false)),
                    journal = listOf(openingOf(PLANTED_PROCESS), changeOf(41, "planted-value")),
                )
                val crash = nativeCrashOf(part.sessionPartId, part.userSessionId)
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("of-the-new-process")
                }
            },
            assertAction = {
                // only this launch's own part is delivered
                val own = getSessionEnvelopes(1).single()
                assertTrue(own.findSessionPartSpan().attribute("emb.session_part_id") != part.sessionPartId)
                assertTrue(journalFiles().none { it.parentFile?.name.orEmpty().contains(part.sessionPartId) })

                val crashLog = nativeCrashLogOf(getLogEnvelopes(2))
                assertEquals("planted-value", crashLog.packedValues()["planted"])
                assertEquals(PLANTED_PROCESS, crashLog.attribute("emb.process_identifier"))
            },
        )
    }

    @Test
    fun `native crash log gets journal values and stale markers`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CONFIG) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            findDataSource<WideLimitStateDataSource>().onStateChange("at-the-crash", clock.now())
            val test = findDataSource<TestStateDataSource>()
            repeat(TEST_STATE_LIMIT + 1) { test.onStateChange("v${it + 1}", clock.now()) }
            persistAfterOneInterval()
        }
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )
        val appLogs = FakeLogRecordExporter()
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("the-new-process", clock.now())
                    embrace.logInfo("of-the-new-process")
                }
            },
        ) {
            val changeLog = getSessionEnvelopes(2).first().findChangeLog()
            val crashLog = getLogEnvelopes(2).map { it.data.logs.orEmpty() }.flatten().single {
                it.attribute("emb.type") == EmbType.System.NativeCrash.value
            }

            assertEquals("at-the-crash", crashLog.packedValues()["test-wide"])
            // the last value the journal lists, which is not the state's last
            assertEquals("v$TEST_STATE_LIMIT", crashLog.packedValues()["test"])
            assertEquals("true", crashLog.attribute("emb.app.state.stale.test"))
            assertNull(crashLog.attribute("emb.app.state.stale.test-wide"))
            assertEquals(changeLog.attribute("emb.app.state.change_limit.test"), TEST_STATE_LIMIT.toString())
            assertTrue(checkNotNull(crashLog.attribute("emb.app.state.seq")).toLong() >= changeLog.listedSequences().last())

            // the app's exporter gets the same values plainly, and no other log of this launch gets the dead process's
            val exported = appLogs.exportedLogs.toList()
            val exportedCrashRecord = exported.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
            val exportedCrash = exportedCrashRecord.attributes
            // the crash log has an explicit event time, so its observed time is the later moment it was emitted
            assertTrue(checkNotNull(exportedCrashRecord.observedTimestamp) > (exportedCrashRecord.timestamp ?: 0L))
            assertEquals(exportedCrashRecord.observedTimestamp.toString(), crashLog.attribute("emb.observed_time_unix_nano"))
            assertEquals("at-the-crash", exportedCrash["emb.app.state.value.test-wide"])
            assertEquals(true, exportedCrash["emb.app.state.stale.test"])
            val ownLog = exported.single { it.body == "of-the-new-process" }.attributes
            assertEquals("the-new-process", ownLog["emb.app.state.value.test"])
            assertEquals("start", ownLog["emb.app.state.value.test-wide"])
        }
    }

    @Test
    fun `unsupported journal version drops the state span and is counted in the next launch's telemetry`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written", clock.now())
            persistAfterOneInterval()
        }
        relaunch(
            setupAction = {
                // a version of the journal that this SDK does not read
                journalFiles().single().writeBytes(byteArrayOf(0x08, 0x63))
            },
            testCaseAction = { recordSession() },
        ) {
            val (dead, own) = getSessionEnvelopes(2)
            assertNull(dead.findChangeLogOrNull())
            assertNull(dead.findSessionPartSpan().attribute("emb.app.state.end_seq"))
            assertEquals("1", own.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop"))
            assertNull(dead.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop"))
        }
    }

    @Test
    fun `launch with the recorder disabled ignores and deletes a leftover journal`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written", clock.now())
            checkNotNull(embrace.startSpan("left-running"))
            persistAfterOneInterval()
        }
        relaunch(
            remoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            // the copy of the configuration that the dead process cached would otherwise be the one this launch reads
            setupAction = { File(remoteConfigDir(), PersistedConfig.CACHED_CONFIG_FILE_NAME).delete() },
        ) {
            val envelope = getSessionEnvelopes(1).single()
            assertNull(envelope.findChangeLogOrNull())
            assertNull(envelope.findSpanByName("left-running").attribute("emb.app.state.end_seq"))
            // the journal file was deleted with its directory
            assertTrue(journalFiles().isEmpty())
        }
    }

    @Test
    fun `unsent change records are not replayed to exporters after a restart`() {
        killActiveSessionPart {
            testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true
            findDataSource<TestStateDataSource>().onStateChange("never-told", clock.now())
            persistAfterOneInterval()
        }
        val appLogs = FakeLogRecordExporter()
        relaunch(
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = { recordSession() },
        ) {
            val dead = getSessionEnvelopes(2).first()
            // Embrace is sent the change with the dead part
            assertEquals(listOf("never-told"), dead.findChangeLog().listedValuesOf("test"))
            // the app is sent only what this launch records: this fails once a launch replays what a dead one left
            val told = appLogs.exportedLogs.toList().filter { it.eventName == "emb.app.state.change" }
            assertTrue(told.none { it.attributes["emb.app.state.new_value"] == "never-told" })
        }
    }

    /**
     * Records a foreground part that the process dies in the middle of, after [action] has run in it.
     */
    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    persistDueWrites()
                    action()
                }
                killProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
    }

    /**
     * Starts the next process, which delivers what the previous one left, and runs [assertAction] against what it
     * delivers.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = stateRecorderRemoteConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = testCaseAction,
            assertAction = assertAction,
        )
    }

    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(WRITE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        PERSISTENCE_WORKERS.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    /**
     * Kills the process: every write still waiting dies with it.
     */
    private fun killProcess() {
        PERSISTENCE_WORKERS.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    /**
     * The state journals of the session parts on the device.
     */
    private fun journalFiles(): List<File> =
        testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
            .walkTopDown()
            .filter { it.name == "state_journal.pb" }
            .toList()

    private fun nativeCrashOf(sessionPartId: String, userSessionId: String) = NativeCrashData(
        nativeCrashId = "dead-process-crash",
        sessionPartId = sessionPartId,
        userSessionId = userSessionId,
        timestamp = 0L,
        crash = "crash",
        symbols = null,
    )

    private fun nativeCrashLogOf(envelopes: List<Envelope<LogPayload>>): Log =
        envelopes.flatMap { it.data.logs.orEmpty() }.single { it.attribute("emb.type") == EmbType.System.NativeCrash.value }

    /** A session part that an earlier process could have left, with ids that no part of this process has. */
    private fun plantedPart() = SessionPartDirectory(
        timestamp = SdkIntegrationTestRule.DEFAULT_SDK_START_TIME_MS - PLANTED_PART_AGE_MS,
        uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
        userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    )

    /**
     * Writes to the device what a process that has died left of [part]: its envelope's resource and metadata, the spans
     * that had [ended], those still [running], and its state [journal].
     */
    private fun EmbraceSetupInterface.plantDeadPart(
        part: SessionPartDirectory,
        ended: List<Span>,
        running: List<Span> = emptyList(),
        journal: List<StateJournalRecord>,
    ) {
        val sessionsDir = lazyOf(testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile())
        check(File(sessionsDir.value, part.dirName).mkdirs())
        val target = SessionPartWriteTarget(sessionsDir, getClock()) { part }
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata() },
            resourceSource = { EnvelopeResource(appVersion = PLANTED_APP_VERSION) },
            envelopeVersion = "0.1.0",
            envelopeType = "spans",
            sharedLibSymbolMappingSource = { null },
            errorHandler = getFakeErrorHandler(),
        ).write()
        CompletedSpansWriter(target, getFakeErrorHandler()).write(ended)
        if (running.isNotEmpty()) {
            SpanSnapshotsWriter(target, getFakeErrorHandler()).write(running)
        }
        if (journal.isNotEmpty()) {
            val writer = StateJournalWriter(target, getFakeErrorHandler())
            journal.forEach { check(writer.append(it)) }
            writer.close()
        }
    }

    private fun sessionPartSpan(part: SessionPartDirectory, spanId: String, processIdentifier: String?, ended: Boolean) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = spanId,
        name = "emb-session",
        startTimeNanos = part.timestamp.millisToNanos(),
        endTimeNanos = if (ended) (part.timestamp + PLANTED_PART_LENGTH_MS).millisToNanos() else null,
        status = Span.Status.UNSET,
        events = emptyList(),
        attributes = listOfNotNull(
            Attribute(key = "emb.type", data = "ux.session"),
            Attribute(key = "emb.state", data = "foreground"),
            processIdentifier?.let { Attribute(key = "emb.process_identifier", data = it) },
            Attribute(key = "emb.session_part_id", data = part.sessionPartId),
            Attribute(key = "emb.user_session_id", data = part.userSessionId),
        ),
        links = emptyList(),
    )

    private fun openingOf(processIdentifier: String) = StateJournalRecord.Opening(
        processIdentifier = processIdentifier,
        sequence = 40,
        partStartTimeMs = SdkIntegrationTestRule.DEFAULT_SDK_START_TIME_MS - PLANTED_PART_AGE_MS,
        values = listOf(StateValue("planted", "opening-value", false)),
        notInSessionCounts = emptyList(),
    )

    private fun changeOf(sequence: Long, value: String) = StateJournalRecord.Change(
        sequence = sequence,
        timestampMs = SdkIntegrationTestRule.DEFAULT_SDK_START_TIME_MS - PLANTED_PART_AGE_MS + sequence,
        name = "planted",
        value = value,
        generated = false,
        attributes = emptyList(),
    )

    /**
     * Overwrites the content of the one journal record that holds [text], and leaves the record's frame as it was, so
     * that the record is all there and decodes to nothing.
     */
    private fun File.garbleRecordHolding(text: String) {
        val bytes = readBytes()
        val needle = text.toByteArray()
        var position = VERSION_FRAME_BYTES
        while (position < bytes.size) {
            // each record is a tag byte, its length as a varint, and then that many bytes
            var length = 0
            var shift = 0
            var cursor = position + 1
            do {
                val byte = bytes[cursor++].toInt()
                length = length or ((byte and 0x7F) shl shift)
                shift += 7
            } while (byte and 0x80 != 0)
            val content = cursor until cursor + length
            val holdsText = (content.first..content.last - needle.size + 1).any { start ->
                needle.indices.all { bytes[start + it] == needle[it] }
            }
            if (holdsText) {
                content.forEach { bytes[it] = -1 }
                writeBytes(bytes)
                return
            }
            position = cursor + length
        }
        error("No journal record holds $text")
    }

    private fun remoteConfigDir(): File =
        testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.REMOTE_CONFIG).toFile()

    private fun storedNativeCrash(crash: NativeCrashData, nowMs: Long) = StoredNativeCrashData(
        sessionMetadata = null,
        crashMetadata = StoredTelemetryMetadata(
            timestamp = nowMs,
            uuid = "EB96C6A8AF09449A8547C7703CE6BDAE",
            processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
            envelopeType = SupportedEnvelopeType.CRASH,
            complete = false,
            payloadType = PayloadType.NATIVE_CRASH,
        ),
        cachedCrashEnvelopeMetadata = null,
        nativeCrash = crash,
        partEnvelope = null,
        cachedCrashEnvelope = null,
    )

    private companion object {
        const val WRITE_INTERVAL_MS = DEFAULT_PERIODIC_CACHE_INTERVAL_MS
        const val TEST_STATE_LIMIT = 100

        // the journal's version, which comes before its first record
        const val VERSION_FRAME_BYTES = 2
        const val WAIT_MS = 5_000

        // what a state span carries of how its part opened
        val OPENING_KEY_PREFIXES = listOf("emb.app.state.initial_", "emb.app.state.not_in_session_count.")

        const val PLANTED_PART_AGE_MS = 60_000L
        const val PLANTED_PART_LENGTH_MS = 1_000L
        const val PLANTED_APP_VERSION = "9.9.9-planted"
        const val PLANTED_PROCESS = "planted-process"
        const val PLANTED_SPAN_ID = "aaaaaaaaaaaaaaa1"
        const val OTHER_PLANTED_SPAN_ID = "aaaaaaaaaaaaaaa2"

        val PERSISTENCE_WORKERS = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        val NATIVE_CRASH_CONFIG = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
