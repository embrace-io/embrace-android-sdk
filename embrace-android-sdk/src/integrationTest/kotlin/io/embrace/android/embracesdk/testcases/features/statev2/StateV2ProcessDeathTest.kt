package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.internal.state.journal.StopRecord
import io.embrace.android.embracesdk.internal.state.journal.JournalCodec
import java.io.FileOutputStream
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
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
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile

/**
 * What the next launch delivers for state when the process died while a session part was open.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ProcessDeathTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    @Test
    fun `a killed part arrives later with its persisted transitions flagged as incomplete`() {
        val dead = killInPart {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("a", clock.now())
            clock.tick(10)
            source.onStateChange("b", clock.now())
            clock.tick(10)
            source.onStateChange("c", clock.now())
        }

        relaunch {
            val part = deliveredPart(dead)
            val changeLog = part.requireChangeLog()
            val testEvents = changeLog.stateEvents().filter { it.name == "emb-state-test" }
            assertEquals(listOf("a", "b", "c"), testEvents.map { it.attr(StateAttributes.NEW_VALUE) })
            assertEquals("true", changeLog.attr(StateAttributes.TRUNCATED))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attr("emb.error_code"))
            assertNull(changeLog.attr(StateAttributes.DROPPED_CHANGES))
            assertTrue(changeLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.FINAL_VALUE_PREFIX) == true })
        }
    }

    @Test
    fun `a span left running that started before the last change the journal held gets that change's number as its end number`() {
        val dead = killInPart {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("a", clock.now())
            clock.tick(10)
            embrace.startSpan("started-before-last-change")
            clock.tick(10)
            source.onStateChange("b", clock.now())
            persistSpans()
        }

        relaunch {
            val part = deliveredPart(dead)
            val highest = part.requireChangeLog().stateEvents().maxOf { it.seq() }
            val running = part.span("started-before-last-change")
            assertEquals(Span.Status.ERROR, running.status)
            assertEquals(highest.toString(), running.attr(StateAttributes.END_SEQ))
        }
    }

    @Test
    fun `a span left running that started after the last change the journal held gets no end number`() {
        val dead = killInPart {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("a", clock.now())
            clock.tick(10)
            source.onStateChange("b", clock.now())
            clock.tick(10)
            embrace.startSpan("started-after-last-change")
            persistSpans()
        }

        relaunch {
            val part = deliveredPart(dead)
            val highest = part.requireChangeLog().stateEvents().maxOf { it.seq() }
            val running = part.span("started-after-last-change")
            assertEquals(Span.Status.ERROR, running.status)
            assertEquals(highest.toString(), running.attr(StateAttributes.SEQ))
            assertNull(running.attr(StateAttributes.END_SEQ))
        }
    }

    @Test
    fun `a torn journal yields a gapless prefix ending before the torn record`() {
        val written = (1..20).map { "v$it" }
        val dead = killInPart {
            val source = findDataSource<TestStateDataSource>()
            written.forEach {
                source.onStateChange(it, clock.now())
                clock.tick(1)
            }
        }
        val journal = journalFile(dead)
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 3) }

        relaunch {
            val changeLog = deliveredPart(dead).requireChangeLog()
            val events = changeLog.stateEvents()
            assertEquals(written.dropLast(1), events.filter { it.name == "emb-state-test" }.map { it.attr(StateAttributes.NEW_VALUE) })
            val numbers = events.map { it.seq() }
            assertEquals(numbers.sorted(), numbers)
            numbers.zipWithNext().forEach { (earlier, later) ->
                // no limit is stated, so no number may be missing
                assertEquals(earlier + 1, later)
            }
            assertTrue(changeLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.DROPPED_COUNT_PREFIX) == true })
            assertEquals("true", changeLog.attr(StateAttributes.TRUNCATED))
        }
    }

    @Test
    fun `a journal that cannot be used is left out and counted on the next launch`() {
        val dead = killInPart {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        }
        val journal = journalFile(dead)
        RandomAccessFile(journal, "rw").use { file ->
            file.seek(0)
            file.write(ByteArray(16) { 0x7F })
        }

        relaunch(action = { recordSession() }) {
            val parts = getSessionEnvelopes(2, assertOrdering = false)
            val deadPart = parts.single { it.getSessionPartSpan()?.attr("emb.session_part_id") == dead.sessionPartId }
            assertNull(deadPart.changeLog())
            val newPart = parts.single { it !== deadPart }
            val count = newPart.getSessionPartSpan()?.attr("emb.private.applied_limit.state_journal_unread.drop")
            assertEquals("1", count)
        }
    }

    @Test
    fun `with the feature off in the relaunch a dead part is delivered without a change log and its folder is gone`() {
        val dead = killInPart {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        }
        assertTrue(journalFile(dead).isFile)
        val partFolder = journalFile(dead).parentFile

        relaunch(remote = stateV2RemoteConfig(pct = 0f)) {
            val part = deliveredPart(dead)
            assertNull(part.changeLog())
            assertTrue(part.data.spans.orEmpty().none { it.name?.startsWith(StateAttributes.CHANGE_LOG_EVENT_PREFIX) == true && it.name != "emb-state-test" })
            assertFalse(checkNotNull(partFolder).exists())
        }
    }

    @Test
    fun `a native crash log carries the last values and number the dead process had and marks a state past its limit as stale`() {
        val dead = killInPart(instrumentedConfig = nativeCrashConfig) {
            val source = findDataSource<TestStateDataSource>()
            // the test state accepts 100 changes in a part
            repeat(105) {
                source.onStateChange("v$it", clock.now())
                clock.tick(1)
            }
        }
        val crash = nativeCrashOf(dead)

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            action = {
                recordSession {
                    embrace.logInfo("from the new process")
                }
            },
        ) {
            val changeLog = deliveredPart(dead, delivered = 2).requireChangeLog()
            val lastListed = changeLog.stateEvents().filter { it.name == "emb-state-test" }.last()
            val highestListed = changeLog.stateEvents().maxOf { it.seq() }
            val logs = getLogEnvelopes(2, logsOrderedByTimestamp = false)
            val crashLog = logs.single { envelope -> envelope.data.logs.orEmpty().any { it.attr("emb.type") == EmbType.System.NativeCrash.value } }
                .getLogOfType(EmbType.System.NativeCrash)

            val packed = checkNotNull(crashLog.attr(StateAttributes.PACKED))
            val seq = checkNotNull(crashLog.attr(StateAttributes.SEQ)).toLong()
            assertTrue(seq >= highestListed)
            assertEquals(changeLog.valuesAt(seq), unpack(packed))
            assertEquals(lastListed.attr(StateAttributes.NEW_VALUE), unpack(packed)["test"])
            assertEquals("true", crashLog.attr("${StateAttributes.STALE_PREFIX}test"))
            // incomplete logs still name the cap that was hit, but carry no tallies and no closing values
            assertEquals("true", changeLog.attr(StateAttributes.TRUNCATED))
            assertEquals("100", changeLog.attr(StateAttributes.CHANGE_LIMIT_PREFIX + "test"))
            assertNull(changeLog.attr(StateAttributes.DROPPED_COUNT_PREFIX + "test"))
            assertNull(changeLog.attr(StateAttributes.FINAL_VALUE_PREFIX + "test"))

            val newLog = logs.flatMap { it.data.logs.orEmpty() }.single { it.body == "from the new process" }
            val newValues = unpack(checkNotNull(newLog.attr(StateAttributes.PACKED)))
            assertTrue(checkNotNull(newLog.attr(StateAttributes.SEQ)).toLong() != seq)
            assertEquals("UNKNOWN", newValues["test"])
            assertNull(newLog.attr("${StateAttributes.STALE_PREFIX}test"))
        }
    }

    @Test
    fun `a native crash from a part where no state passed its limit has no stale marker`() {
        val dead = killInPart(instrumentedConfig = nativeCrashConfig) {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("a", clock.now())
            clock.tick(1)
            source.onStateChange("b", clock.now())
        }
        val crash = nativeCrashOf(dead)

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals("b", unpack(checkNotNull(crashLog.attr(StateAttributes.PACKED)))["test"])
            assertTrue(crashLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STALE_PREFIX) == true })
        }
    }

    @Test
    fun `a native crash with no part in progress when the process died carries no state attribute`() {
        killInPart(instrumentedConfig = nativeCrashConfig) {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        }
        val crash = NativeCrashData(
            nativeCrashId = "crash-outside-any-part",
            sessionPartId = "no-such-part",
            userSessionId = "no-such-user-session",
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val crashLog = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }
                .single { it.attr("emb.type") == EmbType.System.NativeCrash.value }
            assertEquals("no-such-part", crashLog.attr("emb.session_part_id"))
            assertTrue(crashLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
        }
    }

    @Test
    fun `replayed change events not yet handed to the app's exporter when the process was killed never reach it later`() {
        val killedProcessExporter = FakeLogRecordExporter()
        val dead = killInPart(
            setupAction = { getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true },
            preSdkStartAction = { embrace.addLogRecordExporter(killedProcessExporter) },
        ) {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("never-replayed-1", clock.now())
            clock.tick(1)
            source.onStateChange("never-replayed-2", clock.now())
        }
        assertTrue(killedProcessExporter.replayedValues().isEmpty())

        val nextExporter = FakeLogRecordExporter()
        relaunch(
            preSdkStartAction = { embrace.addLogRecordExporter(nextExporter) },
            action = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("seen-in-new-process", clock.now())
                }
            },
        ) {
            val replayed = nextExporter.replayedValues()
            assertTrue(replayed.contains("seen-in-new-process"))
            assertTrue(replayed.none { it.startsWith("never-replayed") })
            assertTrue(nextExporter.exportedLogs.none { it.attributes[StateAttributes.ENTITY_ID] == dead.sessionPartId })
            // the dead part's journal still lists the changes, so only the replay was lost
            val changeLog = deliveredPart(dead, delivered = 2).requireChangeLog()
            val listed = changeLog.stateEvents().filter { it.name == "emb-state-test" }.map { it.attr(StateAttributes.NEW_VALUE) }
            assertEquals(listOf("never-replayed-1", "never-replayed-2"), listed)
        }
    }

    @Test
    fun `a native crash after its journal stopped marks every state the journal names as stale`() {
        val dead = killInPart(instrumentedConfig = nativeCrashConfig) {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        }
        // what a writer that gave up leaves at the end of a journal
        FileOutputStream(journalFile(dead), true).use { it.write(JournalCodec.encode(StopRecord)) }
        val crash = nativeCrashOf(dead)

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val changeLog = deliveredPart(dead).requireChangeLog()
            assertEquals("true", changeLog.attr(StateAttributes.TRUNCATED))
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            val named = unpack(checkNotNull(crashLog.attr(StateAttributes.PACKED))).keys
            assertTrue(named.contains("test"))
            named.forEach { name -> assertEquals("true", crashLog.attr(StateAttributes.STALE_PREFIX + name)) }
        }
    }

    @Test
    fun `a native crash whose part journal cannot be used carries no state values`() {
        val dead = killInPart(instrumentedConfig = nativeCrashConfig) {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        }
        RandomAccessFile(journalFile(dead), "rw").use { file ->
            file.seek(0)
            file.write(ByteArray(16) { 0x7F })
        }
        val crash = nativeCrashOf(dead)

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            assertNull(deliveredPart(dead).changeLog())
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertTrue(crashLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
        }
    }

    @Test
    fun `transitions still queued for the worker when the process is killed are lost and the rest are kept`() {
        val dead = killInPart {
            val source = findDataSource<TestStateDataSource>()
            source.onStateChange("written-1", clock.now())
            source.onStateChange("written-2", clock.now())
            // from here the worker never runs again before the kill: these stay in memory
            testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
            source.onStateChange("queued-1", clock.now())
            source.onStateChange("queued-2", clock.now())
        }

        relaunch {
            val changeLog = deliveredPart(dead).requireChangeLog()
            val values = changeLog.stateEvents().filter { it.name == "emb-state-test" }.map { it.attr(StateAttributes.NEW_VALUE) }
            assertEquals(listOf("written-1", "written-2"), values)
            assertEquals("true", changeLog.attr(StateAttributes.TRUNCATED))
        }
    }

    private fun FakeLogRecordExporter.replayedValues(): List<String> = exportedLogs
        .filter { it.eventName == StateAttributes.CHANGE_EVENT_NAME }
        .mapNotNull { it.attributes[StateAttributes.NEW_VALUE]?.toString() }

    /**
     * Records a foreground part, runs [action] in it, and kills the process: what the persistence and replay workers had not run
     * is lost. Returns the part that was open.
     */
    private fun killInPart(
        remote: RemoteConfig = stateV2RemoteConfig(),
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit,
    ): SessionIdsSnapshot {
        lateinit var dead: SessionIdsSnapshot
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remote,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = {
                recordSession(endInBackground = false) {
                    this.action()
                    dead = testRule.services.sessionIdsProvider.getActiveSessionIds()
                }
                killProcess()
            },
        )
        return dead
    }

    /**
     * Starts the next process, which delivers what the dead one left, and runs [assertAction] on what it delivers.
     */
    private fun relaunch(
        remote: RemoteConfig = stateV2RemoteConfig(),
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        // the first launch cached the config it fetched in binary form, which would be read in place of the one set here
        File(testSdkStorage(ApplicationProvider.getApplicationContext<Context>()).dir(SdkDir.REMOTE_CONFIG).toFile(), PersistedConfig.CACHED_CONFIG_FILE_NAME).delete()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remote,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = action,
            assertAction = assertAction,
        )
    }

    private fun EmbraceActionInterface.persistSpans() {
        clock.tick(DEFAULT_PERIODIC_CACHE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun EmbraceActionInterface.persistDueWrites() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).runCurrentlyBlocked()
    }

    private fun killProcess() {
        listOf(Worker.Background.SessionPersistenceWorker, Worker.Background.StateReplayWorker).forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    /**
     * The one part the next launch delivered, which is the dead one when the launch recorded nothing of its own.
     */
    private fun EmbracePayloadAssertionInterface.deliveredPart(
        dead: SessionIdsSnapshot,
        delivered: Int = 1,
    ): Envelope<SessionPartPayload> = getSessionEnvelopes(delivered, assertOrdering = false)
        .single { it.getSessionPartSpan()?.attr("emb.session_part_id") == dead.sessionPartId }

    private fun Envelope<SessionPartPayload>.span(name: String): Span = data.spans.orEmpty().single { it.name == name }

    private fun journalFile(dead: SessionIdsSnapshot): File {
        val root = testSdkStorage(ApplicationProvider.getApplicationContext<Context>())
            .dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        val name = checkNotNull(root.list()).single { SessionPartDirectory.fromDirName(it)?.sessionPartId == dead.sessionPartId }
        return File(File(root, name), JournalWriter.FILE_NAME)
    }

    private fun nativeCrashOf(dead: SessionIdsSnapshot) = NativeCrashData(
        nativeCrashId = "dead-process-crash",
        sessionPartId = dead.sessionPartId,
        userSessionId = dead.userSessionId,
        timestamp = 0L,
        crash = "crash",
        symbols = null,
    )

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
        val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
