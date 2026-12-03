package io.embrace.android.embracesdk.testcases.features.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.assertions.getLogsOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceOtelExportAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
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
import java.io.File

/**
 * What the launch after a process died delivers of state from the journal the dead process left: the change log of the
 * part it died in, the end numbers of what it left running, and the stamp on its native crash.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateJournalAfterDeathTest {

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
    fun `a part from a process that crashed on the JVM is delivered at the next launch with a complete log and limit counts`() {
        val changes = 105
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession {
                    repeat(changes) { reportTestState("value-$it") }
                    simulateJvmUncaughtException(RuntimeException("crash in the part"))
                }
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
        relaunch {
            val envelope = getSessionEnvelopes(1).single()
            assertNotNull(envelope.findSessionPartSpan().attr(EmbSessionAttributes.EMB_CRASH_ID))
            val changeLog = envelope.lastSpanAsChangeLog()
            val refused = changes - TEST_STATE_LIMIT

            assertEquals(Span.Status.UNSET, changeLog.status)
            assertNull(changeLog.attr(StateAttributeKeys.TRUNCATED))
            assertEquals(TEST_STATE_LIMIT, changeLog.changesOf(TEST_STATE).size)
            assertEquals(TEST_STATE_LIMIT.toString(), changeLog.attr(StateAttributeKeys.CHANGE_LIMIT_PREFIX + TEST_STATE))
            assertEquals(refused.toString(), changeLog.attr(StateAttributeKeys.DROPPED_COUNT_PREFIX + TEST_STATE))
            assertEquals(refused.toString(), changeLog.attr(StateAttributeKeys.DROPPED_CHANGES))
            assertEquals("value-${changes - 1}", changeLog.attr(StateAttributeKeys.FINAL_VALUE_PREFIX + TEST_STATE))
            assertNotNull(changeLog.attr(StateAttributeKeys.FINAL_SEQ_PREFIX + TEST_STATE))
        }
    }

    @Test
    fun `a killed part is delivered with a cut short log, end numbers on what it left running and a stamped crash`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            reportTestState("before-span")
            embrace.startSpan("left-running")
            repeat(TEST_STATE_LIMIT + 5) { reportTestState("value-$it") }
            persistAfterOneInterval()
        }
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { storeNativeCrash(deadPart) },
        ) {
            val envelope = getSessionEnvelopes(1).single()
            val changeLog = envelope.lastSpanAsChangeLog()

            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attr("emb.error_code"))
            assertEquals("true", changeLog.attr(StateAttributeKeys.TRUNCATED))
            assertEquals(TEST_STATE_LIMIT.toString(), changeLog.attr(StateAttributeKeys.CHANGE_LIMIT_PREFIX + TEST_STATE))
            listOf(
                StateAttributeKeys.DROPPED_CHANGES,
                StateAttributeKeys.DROPPED_COUNT_PREFIX + TEST_STATE,
                StateAttributeKeys.FINAL_VALUE_PREFIX + TEST_STATE,
                StateAttributeKeys.FINAL_SEQ_PREFIX + TEST_STATE,
            ).forEach { key -> assertNull(key, changeLog.attr(key)) }

            // all changes persisted before the kill are listed with consecutive numbers, up to the point the limit cut them off
            val testValues = changeLog.changesOf(TEST_STATE).map { it.attr(StateAttributeKeys.NEW_VALUE) }
            assertEquals(listOf("before-span") + (0 until TEST_STATE_LIMIT - 1).map { "value-$it" }, testValues)
            val initialSeq = checkNotNull(changeLog.attr(StateAttributeKeys.INITIAL_SEQ)).toLong()
            val seqs = changeLog.events.orEmpty().map { it.seqNumber() }
            assertEquals((initialSeq + 1..initialSeq + seqs.size).toList(), seqs)

            // the highest number in the journal belongs to the first change the limit refused
            val highestSeq = seqs.last() + 1
            val leftRunning = checkNotNull(envelope.data.spans).single { it.name == "left-running" }
            assertEquals(Span.Status.ERROR, leftRunning.status)
            assertEquals(highestSeq.toString(), leftRunning.attr(StateAttributeKeys.END_SEQ))
            assertEquals(highestSeq.toString(), envelope.findSessionPartSpan().attr(StateAttributeKeys.END_SEQ))

            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals(deadPart.sessionPartId, crashLog.attr(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertTrue(checkNotNull(crashLog.attr(StateAttributeKeys.PACKED)).contains("$TEST_STATE=value-${TEST_STATE_LIMIT - 2}"))
            assertEquals(highestSeq.toString(), crashLog.attr(StateAttributeKeys.SEQ))
            assertEquals(listOf(StateAttributeKeys.STALE_PREFIX + TEST_STATE), crashLog.keysStartingWith(StateAttributeKeys.STALE_PREFIX))
            assertEquals("true", crashLog.attr(StateAttributeKeys.STALE_PREFIX + TEST_STATE))
        }
    }

    @Test
    fun `the crash of a dead part with no session span is stamped from its journal and the part is deleted`() {
        lateinit var deadPart: SessionIdsSnapshot
        lateinit var deadProcess: String
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            deadProcess = testRule.services.otelSdkConfig.processIdentifier
            reportTestState("last-before-kill")
            persistAfterOneInterval()
        }
        val partDirectory = deadPartDirectory(deadPart.sessionPartId)
        listOf("span_snapshots.pb", "completed_spans.pb").forEach { File(partDirectory, it).delete() }
        assertTrue(File(partDirectory, JOURNAL_FILE_NAME).exists())

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = {
                // a part that cannot be resurrected is reported as an SDK error
                getFakeErrorHandler().throwOnSdkError = false
                storeNativeCrash(deadPart)
            },
        ) {
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals(deadPart.sessionPartId, crashLog.attr(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertEquals(deadPart.userSessionId, crashLog.attr(EmbSessionAttributes.EMB_USER_SESSION_ID))
            assertTrue(checkNotNull(crashLog.attr(StateAttributeKeys.PACKED)).contains("$TEST_STATE=last-before-kill"))
            assertNotNull(crashLog.attr(StateAttributeKeys.SEQ))
            // the journal names the process that died, which is not this one; with no span, nothing of the span's is carried
            assertEquals(deadProcess, crashLog.attr(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
            assertNotEquals(testRule.services.otelSdkConfig.processIdentifier, deadProcess)
            assertEquals("background", crashLog.attr(EmbSessionAttributes.EMB_STATE))
            assertNull(crashLog.attr(EmbCommonAttributes.EMB_EXPERIMENTS))
            assertEquals(0, getSessionEnvelopes(0).size)
            assertFalse(partDirectory.exists())
        }
    }

    @Test
    fun `with the switch off, the next launch delivers a dead part without a change log, end numbers or crash stamp`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            embrace.startSpan("left-running")
            reportTestState("after-span")
            persistAfterOneInterval()
        }
        val partDirectory = deadPartDirectory(deadPart.sessionPartId)
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            remoteConfig = v2Config(stateV2 = false),
            setupAction = {
                dropConfigCachedByLastProcess()
                storeNativeCrash(deadPart)
            },
        ) {
            assertFalse(testRule.services.configService.stateCaptureV2Enabled)
            val envelope = getSessionEnvelopes(1).single()
            val spans = checkNotNull(envelope.data.spans)
            assertTrue(spans.none { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME })
            assertTrue(spans.all { it.attr(StateAttributeKeys.END_SEQ) == null })

            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals(emptyList<String>(), crashLog.keysStartingWith(StateAttributeKeys.STEM))
            assertFalse(partDirectory.exists())
        }
    }

    @Test
    fun `a journal in an unsupported version is skipped and counted once in the launch that finds it`() {
        assertUnreadJournal { journal ->
            val bytes = journal.readBytes()
            // the version is the varint after the first tag
            bytes[1] = 2
            journal.writeBytes(bytes)
        }
    }

    @Test
    fun `a journal whose first record cannot be decoded is left unread, counted once and reported`() {
        assertUnreadJournal(expectReadError = true) { journal ->
            // version 1, then a record holding a field of a wire type that does not exist
            journal.writeBytes(byteArrayOf(0x08, 0x01, 0x12, 0x01, 0x0F))
        }
    }

    @Test
    fun `a dead part delivered by two launches carries the same change log both times`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            reportTestState("delivered-twice")
            persistAfterOneInterval()
        }
        // the first reading launch deletes the part once it is stored; a launch that died before that would not have
        val partDirectory = deadPartDirectory(deadPart.sessionPartId)
        // kept outside the parts directory, where a reader would take it for another part
        val leftBehind = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "part-left-behind")
        assertTrue(partDirectory.copyRecursively(leftBehind))

        lateinit var firstDelivery: Span
        relaunch {
            firstDelivery = getSessionEnvelopes(1).single().lastSpanAsChangeLog()
        }
        assertFalse(partDirectory.exists())
        assertTrue(leftBehind.copyRecursively(partDirectory))

        relaunch {
            val secondDelivery = getSessionEnvelopes(1).single().lastSpanAsChangeLog()
            assertEquals(firstDelivery, secondDelivery)
            assertEquals("delivered-twice", secondDelivery.changesOf(TEST_STATE).last().attr(StateAttributeKeys.NEW_VALUE))
        }
    }

    @Test
    fun `changes that a dead process had not yet replayed are not sent to exporters on the next launch`() {
        killActiveSessionPart(
            setupAction = { getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true },
        ) {
            reportTestState("never-replayed")
            persistAfterOneInterval()
        }
        relaunch(
            testCaseAction = {
                recordSession { reportTestState("replayed-in-this-launch") }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.attributes.toStringMap()[StateAttributeKeys.NEW_VALUE] == "replayed-in-this-launch" }
                awaitLogs(0) { it.attributes.toStringMap()[StateAttributeKeys.NEW_VALUE] == "never-replayed" }
            },
        ) {
            val deadLog = getSessionEnvelopes(2).first().lastSpanAsChangeLog()
            assertEquals("never-replayed", deadLog.changesOf(TEST_STATE).last().attr(StateAttributeKeys.NEW_VALUE))
        }
    }

    @Test
    fun `a throw while the dead part's crash log is emitted leaves no dead values on later logs`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            reportTestState("dead-value")
            persistAfterOneInterval()
        }
        var throws = 0
        val throwingProcessor = FakeLogRecordProcessor { log ->
            if (log.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value) {
                throws++
                throw IllegalStateException("processor fails on the crash log")
            }
        }
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { storeNativeCrash(deadPart) },
            preSdkStartAction = { embrace.addLogRecordProcessor(throwingProcessor) },
            testCaseAction = {
                recordSession {
                    reportTestState("current-value")
                    embrace.logInfo("after the crash was sent")
                }
            },
        ) {
            assertEquals(1, throws)
            val logs = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }
            val crashLog = logs.single { it.attr(EmbType.System.NativeCrash.key) == EmbType.System.NativeCrash.value }
            assertTrue(checkNotNull(crashLog.attr(StateAttributeKeys.PACKED)).contains("$TEST_STATE=dead-value"))

            val laterLog = logs.single { it.body == "after the crash was sent" }
            val packed = checkNotNull(laterLog.attr(StateAttributeKeys.PACKED))
            assertTrue(packed, packed.contains("$TEST_STATE=current-value"))
            assertFalse(packed, packed.contains("dead-value"))
            assertEquals(emptyList<String>(), laterLog.keysStartingWith(StateAttributeKeys.STALE_PREFIX))
        }
    }

    @Test
    fun `a native crash whose part is not on disk carries no state`() {
        val crash = NativeCrashData(
            nativeCrashId = "crash-with-no-part",
            sessionPartId = "0123456789ABCDEF0123456789ABCDEF",
            userSessionId = "FEDCBA9876543210FEDCBA9876543210",
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )
        testRule.runTest(
            instrumentedConfig = nativeCrashConfig,
            persistedRemoteConfig = v2Config(),
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            testCaseAction = {},
            assertAction = {
                val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
                assertEquals(crash.sessionPartId, crashLog.attr(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(emptyList<String>(), crashLog.keysStartingWith(StateAttributeKeys.STEM))
                // nothing tells which process died, so the log names none
                assertNull(crashLog.attr(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
            },
        )
    }

    /**
     * Kills a part after a change, damages its journal with [damage], and checks the next launch leaves it unread: the
     * part is delivered without a change log, its crash without a stamp, and the launch counts it once however many of
     * its parts end.
     */
    private fun assertUnreadJournal(expectReadError: Boolean = false, damage: (File) -> Unit) {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            reportTestState("in-damaged-journal")
            persistAfterOneInterval()
        }
        damage(File(deadPartDirectory(deadPart.sessionPartId), JOURNAL_FILE_NAME))

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = !expectReadError
                storeNativeCrash(deadPart)
            },
            testCaseAction = {
                recordSession()
                recordSession()
            },
        ) {
            val envelopes = getSessionEnvelopes(3)
            val dead = envelopes.single { it.partId() == deadPart.sessionPartId }
            assertTrue(checkNotNull(dead.data.spans).none { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME })
            assertEquals(1, envelopes.sumOf { it.findSessionPartSpan().attr(UNREAD_COUNT)?.toInt() ?: 0 })
            assertTrue(envelopes.filter { it !== dead }.all { it.hasChangeLog() })

            // a tracked read error is also sent, as an internal error log in an envelope of its own
            val crashLog = getLogEnvelopes(if (expectReadError) 2 else 1)
                .flatMap { it.getLogsOfType(EmbType.System.NativeCrash) }
                .single()
            assertEquals(emptyList<String>(), crashLog.keysStartingWith(StateAttributeKeys.STEM))

            val readErrors = testRule.setup.getFakeErrorHandler().sdkErrorMessages
                .filter { it.msg == SdkErrorType.StateJournalReadFail.toString() }
            assertEquals(if (expectReadError) 1 else 0, readErrors.size)
        }
    }

    /**
     * Records a foreground part, runs [action] in it, and kills the process while the part is still running, so every
     * write still waiting dies with it.
     */
    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = v2Config(),
            setupAction = setupAction,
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
     * Starts the next process after the last one died or crashed.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = v2Config(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        otelExportAssertion: EmbraceOtelExportAssertionInterface.() -> Unit = {},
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
            otelExportAssertion = otelExportAssertion,
        )
    }

    private fun EmbraceActionInterface.reportTestState(value: String) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(10))
    }

    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(DEFAULT_PERIODIC_CACHE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    private fun killProcess() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    private fun EmbraceSetupInterface.storeNativeCrash(part: SessionIdsSnapshot) {
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = part.sessionPartId,
            userSessionId = part.userSessionId,
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )
        setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
    }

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

    /**
     * The last process cached the config it ran with, and a launch reads that cache before the config the test persists.
     */
    private fun dropConfigCachedByLastProcess() {
        val configDirectory = testSdkStorage(ApplicationProvider.getApplicationContext<Context>()).dir(SdkDir.REMOTE_CONFIG).toFile()
        File(configDirectory, PersistedConfig.CACHED_CONFIG_FILE_NAME).delete()
    }

    private fun deadPartDirectory(partId: String): File {
        val root = testSdkStorage(ApplicationProvider.getApplicationContext<Context>())
            .dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS)
            .toFile()
        return checkNotNull(root.listFiles()?.singleOrNull { it.isDirectory && it.name.endsWith(partId) }) {
            "no directory for part $partId in ${root.list()?.toList()}"
        }
    }

    private fun v2Config(stateV2: Boolean = true) = RemoteConfig(
        pctStateV2Enabled = if (stateV2) 100.0f else 0.0f,
        pctMultiFilePersistenceEnabled = 100.0f,
    )

    private fun Envelope<SessionPartPayload>.lastSpanAsChangeLog(): Span {
        val last = checkNotNull(data.spans).last()
        assertEquals(StateAttributeKeys.CHANGE_LOG_SPAN_NAME, last.name)
        return last
    }

    private fun Envelope<SessionPartPayload>.hasChangeLog(): Boolean =
        data.spans?.lastOrNull()?.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME

    private fun Envelope<SessionPartPayload>.partId(): String? = findSessionPartSpan().attr(EmbSessionAttributes.EMB_SESSION_PART_ID)

    private fun Span.changesOf(name: String) = events.orEmpty().filter { it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + name }

    private fun Span.attr(key: String): String? = attributes?.findAttributeValue(key)

    private fun SpanEvent.attr(key: String): String? = attributes?.findAttributeValue(key)

    private fun SpanEvent.seqNumber(): Long = checkNotNull(attr(StateAttributeKeys.SEQ)).toLong()

    private fun Log.attr(key: String): String? = attributes?.findAttributeValue(key)

    private fun Log.keysStartingWith(stem: String): List<String> =
        attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(stem) }

    private companion object {
        const val TEST_STATE = "test"
        const val TEST_STATE_LIMIT = 100
        const val JOURNAL_FILE_NAME = "state_journal.pb"
        const val UNREAD_COUNT = "emb.private.applied_limit.state_journal_unread.drop"

        val persistenceWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
