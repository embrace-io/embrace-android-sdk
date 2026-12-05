package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * What the next launch delivers of state for a part whose process died, from the files the dead process left.
 */
@RunWith(AndroidJUnit4::class)
internal class StateDeadProcessTest : StateV2TestBase() {

    @Test
    fun `JVM crash part delivers all changes without the truncated flag`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            testCaseAction = {
                recordSession(endInBackground = false) {
                    reportTestV2("first")
                    clock.tick()
                    reportTestV2("second")
                    simulateJvmUncaughtException(RuntimeException("crash"))
                }
                killProcess()
            },
        )
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertEquals(listOf("first", "second"), changeLog.changesOf(NAME).map { it.attribute(NEW_VALUE) })
            assertNull(changeLog.attribute(TRUNCATED))
        }
    }

    @Test
    fun `killed part delivers journaled changes with the truncated flag and open spans end at the max seq`() {
        killActiveSessionPart {
            reportTestV2("first")
            embrace.startSpan("started-before")
            clock.tick()
            reportTestV2("second")
            embrace.startSpan("started-after")
            persistAfterOneInterval()
        }
        relaunch {
            val envelope = getSessionEnvelopes(1).single()
            val changeLog = envelope.changeLog()
            val listed = changeLog.changesOf(NAME)
            assertEquals(listOf("first", "second"), listed.map { it.attribute(NEW_VALUE) })
            assertEquals("true", changeLog.attribute(TRUNCATED))
            val highest = checkNotNull(listed.last().longAttribute(SEQ))
            assertEquals(highest, envelope.spanNamed("started-before").longAttribute(END_SEQ))
            assertEquals(highest, envelope.spanNamed("started-after").longAttribute(SEQ))
            assertNull(envelope.spanNamed("started-after").attribute(END_SEQ))
        }
    }

    @Test
    fun `kill mid-write drops only the partial final record`() {
        killActiveSessionPart {
            reportTestV2("first")
            clock.tick()
            reportTestV2("second")
        }
        val journal = deadJournal()
        journal.writeBytes(journal.readBytes().let { it.copyOf(it.size - 2) })
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertEquals(listOf("first"), changeLog.changesOf(NAME).map { it.attribute(NEW_VALUE) })
            assertEquals("true", changeLog.attribute(TRUNCATED))
        }
    }

    @Test
    fun `undecodable middle record leaves an unmarked gap in the change log`() {
        killActiveSessionPart {
            reportTestV2("first")
            clock.tick()
            reportTestV2("second")
            clock.tick()
            reportTestV2("third")
        }
        val journal = deadJournal()
        val bytes = journal.readBytes()
        val second = recordBodies(bytes).single { String(bytes.sliceArray(it), Charsets.ISO_8859_1).contains("second") }
        bytes[second.first] = INVALID_FIELD_KEY
        journal.writeBytes(bytes)
        relaunch(setupAction = { getFakeErrorHandler().throwOnSdkError = false }) {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            val listed = changeLog.changesOf(NAME)
            assertEquals(listOf("first", "third"), listed.map { it.attribute(NEW_VALUE) })
            val (firstSeq, thirdSeq) = listed.map { checkNotNull(it.longAttribute(SEQ)) }
            assertEquals(firstSeq + 2, thirdSeq)
            assertEquals("true", changeLog.attribute(TRUNCATED))
            assertTrue(changeLog.attributes.orEmpty().none { it.key?.contains("limit") == true || it.key?.contains("dropped") == true })
            assertEquals(listOf("StateJournalDecodeFail"), trackedErrors())
        }
    }

    @Test
    fun `unreadable journal count rides on the payload of the launch that found it`() {
        killActiveSessionPart {
            reportTestV2("first")
        }
        val journal = deadJournal()
        val bytes = journal.readBytes()
        bytes[recordBodies(bytes).first().first] = INVALID_FIELD_KEY
        journal.writeBytes(bytes)
        relaunch(
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            testCaseAction = { recordSession() },
        ) {
            val (dead, next) = getSessionEnvelopes(2, assertOrdering = false)
                .sortedBy { checkNotNull(it.findSessionPartSpan().startTimeNanos) }
            assertTrue(dead.data.spans.orEmpty().none { it.name == "emb-states" })
            assertEquals("1", next.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop"))
            assertTrue(next.data.spans.orEmpty().any { it.name == "emb-states" })
            assertEquals(listOf("StateJournalDecodeFail"), trackedErrors())
        }
    }

    @Test
    fun `native crash log uses the dead journal's values and flags over-limit states`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CAPTURED) {
            reportTestV2("last-listed")
            repeat(LIMIT + 1) { i -> findDataSource<TestStateDataSource>().onStateChange("value-$i", clock.tick()) }
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
        }
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CAPTURED,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(deadPart, getClock().now(), crashTimeMs = 0L)) },
        ) {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            val values = crashLog.packedValues()
            assertEquals("last-listed", values[NAME])
            assertEquals("value-${LIMIT - 1}", values["test"])
            // the limit record carries the max seq here
            val lastListed = checkNotNull(changeLog.changesOf("test").last().longAttribute(SEQ))
            assertEquals(lastListed + 1, crashLog.seq())
            assertEquals("true", crashLog.attribute("emb.app.state.stale.test"))
            assertNull(crashLog.attribute("emb.app.state.stale.$NAME"))
        }
    }

    @Test
    fun `queued replay events of a killed process are not emitted after relaunch`() {
        val deadProcessExporter = FakeLogRecordExporter()
        val exporter = FakeLogRecordExporter()
        killActiveSessionPart(
            setupAction = { getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true },
            preSdkStartAction = { embrace.addLogRecordExporter(deadProcessExporter) },
        ) {
            reportTestV2("not-handed-over")
        }
        assertTrue(deadProcessExporter.exportedLogs.none { it.eventName?.startsWith("emb.app.state.") == true })
        relaunch(preSdkStartAction = { embrace.addLogRecordExporter(exporter) }) {
            getSessionEnvelopes(1)
            assertTrue(exporter.exportedLogs.none { it.attributes[NEW_VALUE] == "not-handed-over" })
        }
    }

    @Test
    fun `dead part missing its session span is dropped while its crash gets journal values`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CAPTURED) {
            reportTestV2("last-listed")
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
        }
        val partDir = deadJournal().parentFile
        listOf("completed_spans.pb", "span_snapshots.pb").forEach { File(partDir, it).delete() }
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CAPTURED,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(deadPart, getClock().now(), crashTimeMs = 0L)) },
            testCaseAction = { recordSession() },
        ) {
            val delivered = getSessionEnvelopes(1).single()
            assertTrue(delivered.findSessionPartSpan().attribute("emb.session_part_id") != deadPart.sessionPartId)
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals(deadPart.sessionPartId, crashLog.attribute("emb.session_part_id"))
            assertEquals("last-listed", crashLog.packedValues()[NAME])
            assertEquals("background", crashLog.attribute("emb.state"))
            val deadProcess = checkNotNull(crashLog.attribute("emb.process_identifier"))
            assertTrue(deadProcess.isNotEmpty())
            assertTrue(deadProcess != delivered.findSessionPartSpan().attribute("emb.process_identifier"))
        }
    }

    @Test
    fun `changes after the last part ends are never delivered`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession()
                reportTestV2("after-the-last-part")
                killProcess()
            },
            assertAction = {
                val changeLog = getSessionEnvelopes(1).single().changeLog()
                assertTrue(changeLog.changesOf(NAME).none { it.attribute(NEW_VALUE) == "after-the-last-part" })
            },
        )
        relaunch(testCaseAction = { recordSession() }) {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertFalse(changeLog.initialValues().containsValue("after-the-last-part"))
            // the next process counts its own first value alone
            assertEquals("1", changeLog.attribute("emb.app.state.not_in_session_count.$NAME"))
        }
    }

    @Test
    fun `native crash log keeps its crash time while OTel observed time is the send time with v2 on`() {
        assertCrashObservedTime(V2_ON)
    }

    @Test
    fun `native crash log keeps its crash time while OTel observed time is the send time with v2 off`() {
        assertCrashObservedTime(V2_OFF)
    }

    @Test
    fun `a log processor throwing on the crash log leaves later logs on live state only`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CAPTURED) {
            reportTestV2("dead-process-value")
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
        }
        var threwOnCrash = false
        // the throw lands while the crash log's dead state is in flight; the OTel pipeline contains it
        val failingProcessor = FakeLogRecordProcessor(onEmitAction = { log ->
            if (log.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value) {
                threwOnCrash = true
                throw IllegalStateException(CRASH_SEND_FAILURE)
            }
        })
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CAPTURED,
            setupAction = {
                val nowMs = getClock().now()
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(deadPart, nowMs, crashTimeMs = nowMs))
            },
            preSdkStartAction = { embrace.addLogRecordProcessor(failingProcessor) },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("before the live change")
                    reportTestV2("live-value")
                    embrace.logInfo("after the live change")
                }
            },
        ) {
            assertTrue(threwOnCrash)
            val logs = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }
            val liveLogs = logs.filter { it.attribute(EmbType.System.NativeCrash.key) != EmbType.System.NativeCrash.value }
            assertEquals(listOf("before the live change", "after the live change"), liveLogs.map { it.body })
            liveLogs.forEach { log ->
                assertTrue(log.body.orEmpty(), log.packedValues()[NAME] != "dead-process-value")
                assertNull(log.attribute("emb.app.state.stale.$NAME"))
            }
            assertEquals("live-value", liveLogs.single { it.body == "after the live change" }.packedValues()[NAME])
        }
    }

    /**
     * Records a foreground part with [action] in it, has its writes run, and kills the process in the middle of it.
     */
    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = V2_ON,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = {
                recordSession(endInBackground = false) {
                    persistAfterOneInterval()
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
     * Starts the next process, runs [testCaseAction] in it and [assertAction] on what it delivers.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = V2_ON,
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

    private fun assertCrashObservedTime(relaunchConfig: RemoteConfig) {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CAPTURED) {
            reportTestV2("before the crash")
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
        }
        val exporter = FakeLogRecordExporter()
        var relaunchMs = 0L
        var crashTimeMs = 0L
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CAPTURED,
            remoteConfig = relaunchConfig,
            setupAction = {
                relaunchMs = getClock().now()
                crashTimeMs = relaunchMs - CRASH_AGE_MS
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(deadPart, relaunchMs, crashTimeMs))
            },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
        ) {
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            val exported = exporter.exportedLogs.single {
                it.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value
            }
            assertEquals(crashTimeMs.millisToNanos(), exported.timestamp)
            val observedNanos = checkNotNull(exported.observedTimestamp)
            assertTrue(observedNanos >= relaunchMs.millisToNanos())
            assertEquals("$observedNanos", crashLog.attribute("emb.observed_time_unix_nano"))
        }
    }

    private fun trackedErrors(): List<String> = testRule.setup.getFakeErrorHandler().sdkErrorMessages.map { it.msg }

    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(DEFAULT_PERIODIC_CACHE_INTERVAL_MS)
        PERSISTENCE_WORKERS.forEach { testRule.setup.getFakedWorkerExecutor(it).runCurrentlyBlocked() }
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
     * The journal of the one part a dead process left.
     */
    private fun deadJournal(): File {
        val parts = testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        return checkNotNull(parts.walkTopDown().singleOrNull { it.name == "state_journal.pb" }) { "no journal in $parts" }
    }

    /**
     * The bytes of each record frame's body in a journal, in order. A frame is a field key, its length and its body.
     */
    private fun recordBodies(bytes: ByteArray): List<IntRange> {
        val bodies = mutableListOf<IntRange>()
        var position = 0
        while (position < bytes.size) {
            val key = bytes[position++].toInt()
            when (key and WIRE_TYPE_MASK) {
                WIRE_TYPE_VARINT -> position = skipVarint(bytes, position).second
                WIRE_TYPE_LENGTH -> {
                    val (length, bodyStart) = skipVarint(bytes, position)
                    position = bodyStart + length.toInt()
                    bodies.add(bodyStart until position)
                }
                else -> error("unexpected key $key at ${position - 1}")
            }
        }
        return bodies
    }

    private fun skipVarint(bytes: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var position = start
        while (true) {
            val byte = bytes[position++].toInt()
            value = value or ((byte and VARINT_PAYLOAD).toLong() shl shift)
            if (byte and VARINT_CONTINUES == 0) {
                return value to position
            }
            shift += VARINT_SHIFT
        }
    }

    private fun storedNativeCrash(deadPart: SessionIdsSnapshot, nowMs: Long, crashTimeMs: Long) = StoredNativeCrashData(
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
        nativeCrash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = crashTimeMs,
            crash = "crash",
            symbols = null,
        ),
        partEnvelope = null,
        cachedCrashEnvelope = null,
    )

    private companion object {
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val TRUNCATED = "emb.app.state.truncated"
        const val LIMIT = 100
        const val CRASH_AGE_MS = 60_000L
        const val CRASH_SEND_FAILURE = "crash send fails"

        /** A field key with field number 0, which no protobuf message can decode. */
        const val INVALID_FIELD_KEY: Byte = 0x07
        const val WIRE_TYPE_MASK = 0x07
        const val WIRE_TYPE_VARINT = 0
        const val WIRE_TYPE_LENGTH = 2
        const val VARINT_PAYLOAD = 0x7f
        const val VARINT_CONTINUES = 0x80
        const val VARINT_SHIFT = 7

        val PERSISTENCE_WORKERS = listOf(Worker.Background.SessionPersistenceWorker, Worker.Background.PeriodicCacheWorker)

        val NATIVE_CRASH_CAPTURED = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
