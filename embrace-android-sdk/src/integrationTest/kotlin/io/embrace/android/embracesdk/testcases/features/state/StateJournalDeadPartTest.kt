package io.embrace.android.embracesdk.testcases.features.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.ConfigurableStateDataSource
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.changesOf
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.journaledRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.sequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * What the next launch makes of the journal a process left when it died partway through a session part, on the
 * whole SDK and over the files that process wrote.
 */
@RunWith(AndroidJUnit4::class)
internal class StateJournalDeadPartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = fakedWorkers).apply {
            (fakedWorkers - Worker.Background.PeriodicCacheWorker).forEach { getFakedWorkerExecutor(it).blockingMode = false }
            appExportsLogs = false
            appExportsSpans = false
        }
    }

    @Test
    fun `a part its process died in is delivered with the changes written before the kill and says it was cut short`() {
        dieInAPart {
            val test = findDataSource<TestStateDataSource>()
            embrace.startSpan("started-before-the-changes")
            test.onStateChange("first", clock.now())
            clock.tick(5)
            test.onStateChange("second", clock.now())
            embrace.startSpan("started-after-the-changes")
        }

        relaunch {
            val deadPart = getSessionEnvelopes(1).single()
            val changeLog = deadPart.findChangeLog()
            assertEquals(listOf("first", "second"), changeLog.changesOf("test").map { it.attribute(StateAttributes.NEW_VALUE) })
            assertEquals("true", changeLog.attribute(StateAttributes.TRUNCATED))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attribute("emb.error_code"))
            assertEquals(StateAttributes.CHANGE_LOG_SPAN_NAME, deadPart.data.spans?.last()?.name)

            // an unbroken run of numbers that starts right after the part's opening number
            val numbers = changeLog.events.orEmpty().map { it.sequence() }
            val opensAt = checkNotNull(changeLog.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong()
            assertEquals((opensAt + 1..opensAt + numbers.size).toList(), numbers)

            // each span the process left running ends at the last number its journal held
            val last = numbers.last().toString()
            assertEquals(last, deadPart.findSessionPartSpan().attribute(StateAttributes.END_SEQUENCE))
            assertEquals(last, deadPart.findSpansByName("started-before-the-changes").single().attribute(StateAttributes.END_SEQUENCE))
            with(deadPart.findSpansByName("started-after-the-changes").single()) {
                assertEquals(last, attribute(StateAttributes.SEQUENCE))
                assertNull(attribute(StateAttributes.END_SEQUENCE))
            }
        }
    }

    @Test
    fun `a part ended by a jvm crash reaches the next launch with a closed journal and a whole change log`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                recordSession {
                    runDueWrites()
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("first", clock.now())
                    clock.tick(5)
                    test.onStateChange("second", clock.now())
                    simulateJvmUncaughtException(RuntimeException("boom"))
                }
            },
        )

        relaunch {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("first", "second"), changeLog.changesOf("test").map { it.attribute(StateAttributes.NEW_VALUE) })
            assertNull(changeLog.attribute(StateAttributes.TRUNCATED))
            assertNotEquals(Span.Status.ERROR, changeLog.status)
        }
    }

    @Test
    fun `a record torn by the kill is missing from the change log while the earlier ones are there`() {
        dieInAPart {
            val test = findDataSource<TestStateDataSource>()
            test.onStateChange("first", clock.now())
            test.onStateChange("cut-by-the-kill", clock.now())
        }
        with(journalHolding("cut-by-the-kill")) { writeBytes(readBytes().dropLast(3).toByteArray()) }

        relaunch {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("first"), changeLog.changesOf("test").map { it.attribute(StateAttributes.NEW_VALUE) })
            assertEquals("true", changeLog.attribute(StateAttributes.TRUNCATED))
        }
    }

    @Test
    fun `an unusable record leaves the numbers with a hole that the change log does not flag`() {
        val exporter = FakeLogRecordExporter()
        dieInAPart(preSdkStartAction = { embrace.addLogRecordExporter(exporter) }) {
            val test = findDataSource<TestStateDataSource>()
            test.onStateChange("first", clock.now())
            test.onStateChange("unreadable", clock.now())
            embrace.logInfo("made after the unreadable change")
            test.onStateChange("third", clock.now())
        }
        journalHolding("unreadable").makeRecordUnusable("unreadable")

        relaunch(setupAction = { getFakeErrorHandler().throwOnSdkError = false }) {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            val changes = changeLog.changesOf("test")
            assertEquals(listOf("first", "third"), changes.map { it.attribute(StateAttributes.NEW_VALUE) })
            assertEquals(2L, changes[1].sequence() - changes[0].sequence())
            // no limit is stated that would explain the missing number
            assertTrue(changeLog.attributes.orEmpty().none { it.key.orEmpty().contains("change_limit") })

            // the log the dead process made in between had the true value, under the number that is missing here, and
            // this change log gives no hint that it trails for that state
            val log = exporter.exportedLogs.single { it.body == "made after the unreadable change" }
            assertEquals("unreadable", log.attributes[StateAttributes.VALUE_PREFIX + "test"])
            assertEquals(changes[0].sequence() + 1, log.attributes[StateAttributes.SEQUENCE])
            assertNull(changeLog.attribute(StateAttributes.FINAL_SEQUENCE_PREFIX + "test"))
            assertNull(changeLog.attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
        }
    }

    @Test
    fun `an unusable closing record makes a finished part arrive marked as cut short`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                recordSession {
                    runDueWrites()
                    val narrow = addDataSource { args ->
                        ConfigurableStateDataSource(args, name = "narrow", defaultValue = "start", maxTransitions = 2)
                    }
                    listOf("listed", "left-out").forEach { narrow.onStateChange(it, clock.now()) }
                    simulateJvmUncaughtException(RuntimeException("boom"))
                }
            },
        )
        // the value of a change that was left out is written nowhere but in the closing record
        journalHolding("left-out").makeRecordUnusable("left-out")

        relaunch(setupAction = { getFakeErrorHandler().throwOnSdkError = false }) {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("start", "listed"), changeLog.changesOf("narrow").map { it.attribute(StateAttributes.NEW_VALUE) })
            assertEquals("true", changeLog.attribute(StateAttributes.TRUNCATED))
            assertEquals(Span.Status.ERROR, changeLog.status)

            // what only the closing record held is gone, while the limit is still known from its own record
            assertNull(changeLog.attribute(StateAttributes.DROPPED_CHANGES))
            assertNull(changeLog.attribute(StateAttributes.DROPPED_COUNT_PREFIX + "narrow"))
            assertNull(changeLog.attribute(StateAttributes.FINAL_VALUE_PREFIX + "narrow"))
            assertNull(changeLog.attribute(StateAttributes.FINAL_SEQUENCE_PREFIX + "narrow"))
            assertEquals("2", changeLog.attribute(StateAttributes.CHANGE_LIMIT_PREFIX + "narrow"))
        }
    }

    @Test
    fun `where the record of a limit is unusable a cut-short part states no limit and its native crash log flags no state`() {
        lateinit var deadPart: SessionIdsSnapshot
        dieInAPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            val narrow = addDataSource { args ->
                ConfigurableStateDataSource(args, name = "narrow", defaultValue = "start", maxTransitions = 2)
            }
            listOf("listed", "left-out").forEach { narrow.onStateChange(it, clock.now()) }
        }
        journalHolding("listed").makeRecordUnusable { kind, _ -> kind == LIMIT_KIND_TAG }
        val crash = nativeCrashOf(deadPart)

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
                setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now()))
            },
        ) {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("start", "listed"), changeLog.changesOf("narrow").map { it.attribute(StateAttributes.NEW_VALUE) })
            assertEquals("true", changeLog.attribute(StateAttributes.TRUNCATED))
            assertTrue(changeLog.attributes.orEmpty().none { it.key.orEmpty().contains("change_limit") })

            // the crash's log has the last value the journal lists, with nothing to say that a later one was left out
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals("listed", crashLog.packedValues()["narrow"])
            assertNull(crashLog.attribute(StateAttributes.STALE_PREFIX + "narrow"))
            assertEquals(changeLog.events.orEmpty().last().sequence().toString(), crashLog.attribute(StateAttributes.SEQUENCE))
        }
    }

    @Test
    fun `an unusable journal goes unread, and the part is delivered without what it would have given`() {
        dieInAPart {
            val test = findDataSource<TestStateDataSource>()
            embrace.startSpan("left-running")
            test.onStateChange("first", clock.now())
        }
        // a version this SDK does not read
        with(journalHolding("first")) { writeBytes(readBytes().also { it[1] = 7 }) }

        relaunch(testCaseAction = { recordSession() }) {
            // the dead part and the part the next launch records in the foreground
            val parts = getSessionEnvelopes(2)
            val deadPart = parts.single { it.findSpansByName("left-running").isNotEmpty() }
            assertTrue(deadPart.findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).isEmpty())
            assertNull(deadPart.findSpansByName("left-running").single().attribute(StateAttributes.END_SEQUENCE))
            assertNull(deadPart.findSessionPartSpan().attribute(StateAttributes.END_SEQUENCE))

            // the launch that left it unread says so, once, in what it delivers of its own
            // the dead process's first background part also goes out now, if the kill came before it was sent
            val backgroundParts = runCatching { getSessionEnvelopes(1, ProcessState.BACKGROUND) }
                .getOrElse { getSessionEnvelopes(2, ProcessState.BACKGROUND) }
            val ownParts = parts + backgroundParts
            val counted = ownParts.mapNotNull {
                it.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop")
            }
            assertEquals(listOf("1"), counted)
        }
    }

    @Test
    fun `a launch that does not journal state sends the dead part without a change log`() {
        dieInAPart {
            findDataSource<TestStateDataSource>().onStateChange("first", clock.now())
        }

        // the next launch reads its remote config afresh, and not the copy the dead process cached
        sdkFiles().filter { it.name == PersistedConfig.CACHED_CONFIG_FILE_NAME }.forEach { it.delete() }

        relaunch(remoteConfig = journaledRemoteConfig().copy(pctStateJournalEnabled = 0f)) {
            val deadPart = getSessionEnvelopes(1).single()
            assertTrue(deadPart.findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).isEmpty())
            assertNull(deadPart.findSessionPartSpan().attribute(StateAttributes.END_SEQUENCE))
            assertTrue(journals().isEmpty())
        }
    }

    @Test
    fun `a native crash log takes the dead journal's latest listed values and flags a state over its limit as stale`() {
        lateinit var deadPart: SessionIdsSnapshot
        dieInAPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            val test = findDataSource<TestStateDataSource>()
            val narrow = addDataSource { args ->
                ConfigurableStateDataSource(args, name = "narrow", defaultValue = "start", maxTransitions = 2)
            }
            test.onStateChange("at-the-crash", clock.now())
            // its first value and one more are listed, and the rest are past its limit of two, so the last
            // value listed for it is not its last
            listOf("listed", "not-listed", "nor-this").forEach { narrow.onStateChange(it, clock.now()) }
        }
        val crash = nativeCrashOf(deadPart)
        val exporter = FakeLogRecordExporter()

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                // the launch that sends the crash has values of its own, which the crash's log must not get
                findDataSource<TestStateDataSource>().onStateChange("of-the-next-launch", clock.now())
            },
        ) {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            val stamp = crashLog.packedValues()
            assertEquals("at-the-crash", stamp["test"])
            assertEquals("listed", stamp["narrow"])
            assertEquals("true", crashLog.attribute(StateAttributes.STALE_PREFIX + "narrow"))
            assertNull(crashLog.attribute(StateAttributes.STALE_PREFIX + "test"))

            // the number is the highest the journal held: the first change its limit refused
            val lastListed = changeLog.events.orEmpty().last().sequence()
            assertEquals((lastListed + 1).toString(), crashLog.attribute(StateAttributes.SEQUENCE))
            assertEquals("2", changeLog.attribute(StateAttributes.CHANGE_LIMIT_PREFIX + "narrow"))

            // the app's exporter gets the same values and the same flag, one attribute each
            val exported = exporter.exportedLogs.single {
                it.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value
            }
            with(exported.attributes) {
                assertEquals("at-the-crash", get(StateAttributes.VALUE_PREFIX + "test"))
                assertEquals("listed", get(StateAttributes.VALUE_PREFIX + "narrow"))
                assertEquals(true, get(StateAttributes.STALE_PREFIX + "narrow"))
                assertEquals(lastListed + 1, get(StateAttributes.SEQUENCE))
                assertTrue(keys.none { it == StateAttributes.STALE_PREFIX + "test" || it == StateAttributes.PACKED })
            }
            // the sdk gave this log a time, so its moment of logging is there too: as text for Embrace, and in otel's own field
            assertEquals(exported.observedTimestamp.toString(), crashLog.attribute(StateAttributes.OBSERVED_TIME))
        }
    }

    @Test
    fun `events still unemitted when a process died are not sent to the app's exporter by the next launch`() {
        val exporter = FakeLogRecordExporter()
        dieInAPart(preSdkStartAction = { embrace.addLogRecordExporter(FakeLogRecordExporter()) }) {
            // nothing is emitted from here on, as if the process died before its events went out
            testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true
            findDataSource<TestStateDataSource>().onStateChange("never-emitted", clock.now())
        }

        relaunch(preSdkStartAction = { embrace.addLogRecordExporter(exporter) }) {
            val deadPart = getSessionEnvelopes(1).single()
            assertTrue(deadPart.findChangeLog().changesOf("test").any { it.attribute(StateAttributes.NEW_VALUE) == "never-emitted" })
            assertTrue(exporter.exportedLogs.none { it.attributes[StateAttributes.NEW_VALUE] == "never-emitted" })
        }
    }

    private fun dieInAPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = preSdkStartAction,
            testCaseAction = {
                recordSession(endInBackground = false) {
                    runDueWrites()
                    action()
                    // what the part holds of its running spans is written on a delay
                    clock.tick(WRITE_INTERVAL_MS)
                    runDueWrites()
                }
                killProcess()
            },
        )
    }

    private fun relaunch(
        remoteConfig: RemoteConfig = journaledRemoteConfig(),
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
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

    private fun runDueWrites() {
        persistenceWorkers.forEach { testRule.setup.getFakedWorkerExecutor(it).runCurrentlyBlocked() }
    }

    /**
     * Kills the process: whatever a worker had not yet written dies with it.
     */
    private fun killProcess() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    private fun sdkFiles(): List<File> = ApplicationProvider.getApplicationContext<Context>().dataDir.walkTopDown().toList()

    private fun journals(): List<File> = sdkFiles().filter { it.name == "state_journal.pb" }

    private fun journalHolding(text: String): File =
        journals().single { String(it.readBytes(), Charsets.ISO_8859_1).contains(text) }

    private fun nativeCrashOf(deadPart: SessionIdsSnapshot) = NativeCrashData(
        nativeCrashId = "dead-process-crash",
        sessionPartId = deadPart.sessionPartId,
        userSessionId = deadPart.userSessionId,
        timestamp = 0L,
        crash = "crash",
        symbols = null,
    )

    private fun File.makeRecordUnusable(text: String) = makeRecordUnusable { _, content -> content.contains(text) }

    /**
     * Rewrites the first record that [isTheRecord] picks, by the tag of its kind and its bytes as text, so that it is
     * still a whole record and is of no kind the reader knows.
     */
    private fun File.makeRecordUnusable(isTheRecord: (kind: Byte, content: String) -> Boolean) {
        val bytes = readBytes()
        var position = 2
        while (position < bytes.size) {
            check(bytes[position] == RECORD_TAG)
            var length = 0
            var shift = 0
            var cursor = position + 1
            do {
                val byte = bytes[cursor++].toInt()
                length = length or ((byte and 0x7F) shl shift)
                shift += 7
            } while (byte and 0x80 != 0)
            if (isTheRecord(bytes[cursor], String(bytes, cursor, length, Charsets.ISO_8859_1))) {
                bytes[cursor] = UNKNOWN_KIND_TAG
                writeBytes(bytes)
                return
            }
            position = cursor + length
        }
        error("no such record")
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

    private companion object {
        const val WRITE_INTERVAL_MS = DEFAULT_PERIODIC_CACHE_INTERVAL_MS

        // field 2 with a length: one record of the journal
        const val RECORD_TAG: Byte = 0x12

        // field 15 with a length, which no kind of record uses
        const val UNKNOWN_KIND_TAG: Byte = 0x7A

        // field 3 with a length: the kind of record written when a limit first leaves a change out
        const val LIMIT_KIND_TAG: Byte = 0x1A

        val persistenceWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        val fakedWorkers = persistenceWorkers + listOf(
            Worker.Background.StateReplayWorker,
            Worker.Background.NonIoRegWorker,
            Worker.Background.IoRegWorker,
        )

        val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
        )
    }
}
