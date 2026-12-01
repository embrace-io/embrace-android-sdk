package io.embrace.android.embracesdk.testcases.features.appstate

import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSpanAttributes
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceOtelExportAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * What recorded state delivers when a process dies, and what the launch after it does with what the process left.
 *
 * The session persistence worker runs its writes inline until a test blocks it, and a process is killed by shutting down
 * the workers that write, so that anything still waiting on them dies with it.
 */
@Config(shadows = [ShadowActivityManager::class])
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateDeadProcessTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        appStateSetup(
            alsoFaked = listOf(
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.StateReplayWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
            getFakeErrorHandler().throwOnSdkError = false
        }
    }

    private val serializer = TestPlatformSerializer()

    @Test
    fun `a part ended by a JVM crash is delivered whole by the next launch, with what its limits refused`() {
        assumeRecordedState(otelSdkMode)
        val reported = 105
        val limit = 100
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    repeat(reported) { i -> source.onStateChange("value$i", clock.now()) }
                    simulateJvmUncaughtException(RuntimeException("boom"))
                }
            },
            assertAction = { assertEquals(0, getSessionEnvelopes(0).size) },
        )
        closeDeadProcess()

        runLaunch(
            assertAction = {
                val changeLog = getSessionEnvelopes(1, assertOrdering = false).single().changeLog()
                assertNull(changeLog.attr(AppStateKeys.TRUNCATED))
                assertNotEquals(Span.Status.ERROR, changeLog.status)
                val listed = changeLog.listedChanges().filter { it.name == "test" }
                assertEquals((0 until limit).map { "value$it" }, listed.map { it.value })
                assertEquals((reported - limit).toString(), changeLog.attr(AppStateKeys.DROPPED_COUNT + "test"))
                assertEquals("value${reported - 1}", changeLog.attr(AppStateKeys.FINAL_VALUE + "test"))
                assertEquals(
                    (listed.last().seq + (reported - limit)).toString(),
                    changeLog.attr(AppStateKeys.FINAL_SEQ + "test"),
                )
            },
        )
    }

    @Test
    fun `a part left by a killed process is delivered truncated with its changes in order, and its running spans say where they ended`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    listOf("one", "two", "three").forEach { source.onStateChange(it, clock.now()) }
                    checkNotNull(embrace.startSpan("running-before-last-change"))
                    source.onStateChange("four", clock.now())
                    checkNotNull(embrace.startSpan("running-after-last-change"))
                    persistAfterOneInterval()
                    killProcess()
                }
            },
        )
        closeDeadProcess()

        runLaunch(
            remoteConfig = recordedStateConfig(RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f))),
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("new-process", clock.now()) }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2, assertOrdering = false)
                val dead = parts.deliveredAs(deadPartId)
                val changeLog = dead.changeLog()
                assertEquals("true", changeLog.attr(AppStateKeys.TRUNCATED))
                assertEquals(Span.Status.ERROR, changeLog.status)
                assertEquals("failure", changeLog.attr(EmbSpanAttributes.EMB_ERROR_CODE))

                val listed = changeLog.listedChanges()
                assertEquals(listOf("one", "two", "three", "four"), listed.filter { it.name == "test" }.map { it.value })
                val first = checkNotNull(changeLog.attr(AppStateKeys.INITIAL_SEQ)).toLong() + 1
                assertEquals("no number is skipped", (first until first + listed.size).toList(), listed.map { it.seq })
                val highest = listed.last().seq

                assertEquals(highest.toString(), dead.findSpanByName("running-before-last-change").attr(AppStateKeys.END_SEQ))
                assertNull(dead.findSpanByName("running-after-last-change").attr(AppStateKeys.END_SEQ))

                // the new process counts from one again, in the first part it records
                val newFirstPart = getSessionEnvelopes(1, ProcessState.BACKGROUND).single().changeLog()
                assertEquals(1L, newFirstPart.listedChanges().first().seq)
                assertTrue(newFirstPart.listedChanges().all { it.seq < first })
            },
        )
    }

    @Test
    fun `a span started before the window that was never linked receives the dead part's highest number when the next launch delivers it`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    clock.tick(100)
                    val start = clock.now()
                    repeat(70) { i ->
                        clock.tick(10)
                        source.onStateChange("value$i", clock.now())
                    }
                    checkNotNull(embrace.startSpan("unlinked-left-running", startTimeMs = start))
                    persistAfterOneInterval()
                    killProcess()
                }
            },
        )
        closeDeadProcess()

        runLaunch(
            assertAction = {
                val dead = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId)
                val highest = dead.changeLog().listedChanges().maxOf { it.seq }
                val span = dead.findSpanByName("unlinked-left-running")
                assertNull(span.attr(AppStateKeys.SEQ))
                assertEquals(highest.toString(), span.attr(AppStateKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `a journal whose last record was cut by the kill still delivers the records before it, truncated`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    listOf("one", "two", "three").forEach { source.onStateChange(it, clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val journal = checkNotNull(journalOf(deadPartId))
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 3) }

        runLaunch(
            assertAction = {
                val changeLog = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                assertEquals("true", changeLog.attr(AppStateKeys.TRUNCATED))
                val listed = changeLog.listedChanges().filter { it.name == "test" }.map { it.value }
                assertEquals(listOf("one", "two"), listed)
            },
        )
    }

    @Test
    fun `a native crash in a killed part is logged with the dead process's values and the new process's logs carry its own`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    repeat(12) { source.onStateChange("dead$it", clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val crash = nativeCrashOf(deadPartId)
        var highest = 0L

        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("alive", clock.now())
                    embrace.logInfo("from the new process")
                }
            },
            assertAction = {
                val changeLog = getSessionEnvelopes(2, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                highest = changeLog.listedChanges().last().seq
                assertEquals(12L, changeLog.listedChanges().count { it.name == "test" }.toLong())

                val crashLog = nativeCrashLog()
                val stamped = unpack(checkNotNull(crashLog.attr(AppStateKeys.PACKED)))
                assertEquals("dead11", stamped["test"]?.first)
                assertEquals(changeLog.valuesAt(highest), stamped.mapValues { it.value.first })
                assertEquals(highest.toString(), crashLog.attr(AppStateKeys.SEQ))
                assertEquals(emptyList<String>(), crashLog.attributes.keys().filter { it.startsWith(AppStateKeys.STALE) })

                val own = getDeliveredLogs(1) { it.body == "from the new process" }.single()
                assertEquals("alive", unpack(checkNotNull(own.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertTrue(checkNotNull(own.attr(AppStateKeys.SEQ)).toLong() < highest)
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.isNativeCrash() }.single()
                assertEquals("dead11", log.str(AppStateKeys.VALUE + "test"))
                assertEquals(highest, log.num(AppStateKeys.SEQ))
                assertEquals(emptyList<String>(), log.keys().filter { it.startsWith(AppStateKeys.STALE) })
                assertNull(log.str(AppStateKeys.PACKED))
                val own = awaitLogs(1) { it.bodyValue?.asString() == "from the new process" }.single()
                assertEquals("alive", own.str(AppStateKeys.VALUE + "test"))
            },
        )
    }

    @Test
    fun `a native crash log flags a state as stale if the dead part hit that state's own limit`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    repeat(105) { source.onStateChange("value$it", clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val crash = nativeCrashOf(deadPartId)

        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            assertAction = {
                val changeLog = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                assertEquals("true", changeLog.attr(AppStateKeys.TRUNCATED))
                assertEquals("100", changeLog.attr(AppStateKeys.CHANGE_LIMIT + "test"))
                val crashLog = nativeCrashLog()
                assertEquals("true", crashLog.attr(AppStateKeys.STALE + "test"))
                assertEquals(
                    "only the state at its limit is stale",
                    listOf(AppStateKeys.STALE + "test"),
                    crashLog.attributes.keys().filter { it.startsWith(AppStateKeys.STALE) },
                )
                // the journal stopped taking changes at the limit, so the last listed value is the hundredth
                assertEquals("value99", unpack(checkNotNull(crashLog.attr(AppStateKeys.PACKED)))["test"]?.first)
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.isNativeCrash() }.single()
                assertEquals(true, log.attributes.get(AttributeKey.booleanKey(AppStateKeys.STALE + "test")))
            },
        )
    }

    @Test
    fun `a journal containing an undecodable record flags every state it names as stale on the native crash log`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    repeat(6) { source.onStateChange("value$it", clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        // the opening and the first two changes stay readable, then a record of an unknown kind, then what the part went on to write
        insertUndecodableRecordAfter(checkNotNull(journalOf(deadPartId)), wholeRecords = 3)
        val crash = nativeCrashOf(deadPartId)

        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            assertAction = {
                val changeLog = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                assertEquals("true", changeLog.attr(AppStateKeys.TRUNCATED))
                val named = changeLog.attributes.keys()
                    .filter { it.startsWith(AppStateKeys.INITIAL_VALUE) && !it.contains("_type.") }
                    .map { it.removePrefix(AppStateKeys.INITIAL_VALUE) }
                    .toSet() + changeLog.listedChanges().map { it.name }
                assertTrue(named.isNotEmpty())

                val crashLog = nativeCrashLog()
                val stale = crashLog.attributes.keys().filter { it.startsWith(AppStateKeys.STALE) }
                    .map { it.removePrefix(AppStateKeys.STALE) }.toSet()
                assertEquals(named, stale)
                assertEquals("true", crashLog.attr(AppStateKeys.STALE + "test"))
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.isNativeCrash() }.single()
                assertEquals(true, log.attributes.get(AttributeKey.booleanKey(AppStateKeys.STALE + "test")))
            },
        )
    }

    @Test
    fun `a whole record whose text length overflows when read still lets the part be delivered with the records before it`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    listOf("one", "two", "three").forEach { source.onStateChange(it, clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        // a change record of the right length whose name's length reads as a ten byte number past the range of a long
        val overflowingName = byteArrayOf(2, 99, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1)
        val journal = checkNotNull(journalOf(deadPartId))
        val recordsBefore = StateJournalReader.read(journal.readBytes()).let { it as JournalReadResult.Read }.journal
        val wholeRecords = 1 + recordsBefore.changes.indexOfFirst { it.value == "two" } + 1
        insertUndecodableRecordAfter(journal, wholeRecords, overflowingName)

        runLaunch(
            assertAction = {
                val changeLog = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                assertEquals("true", changeLog.attr(AppStateKeys.TRUNCATED))
                val listed = changeLog.listedChanges().filter { it.name == "test" }.map { it.value }
                assertEquals(listOf("one", "two"), listed)
            },
        )
    }

    @Test
    fun `an unreadable-format journal gives the dead part no change log and adds one count to a part of the next launch`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    source.onStateChange("one", clock.now())
                    checkNotNull(embrace.startSpan("left-running"))
                    source.onStateChange("two", clock.now())
                    persistAfterOneInterval()
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val journal = checkNotNull(journalOf(deadPartId))
        journal.writeBytes(journal.readBytes().also { it[HEADER_BYTES - 1] = 9 })

        runLaunch(
            testCaseAction = { recordSession { embrace.logInfo("the launch that read it") } },
            assertAction = {
                val parts = getSessionEnvelopes(2, assertOrdering = false)
                val dead = parts.deliveredAs(deadPartId)
                assertNull(dead.changeLogOrNull())
                assertNull(dead.findSpanByName("left-running").attr(AppStateKeys.END_SEQ))
                val reading = parts.single { it !== dead }
                assertEquals(1, reading.sdkCount("state_journal_unread"))
                assertEquals(0, dead.sdkCount("state_journal_unread"))
                assertTrue(partDirectories(deadPartId).isEmpty())
            },
        )
    }

    @Test
    fun `a native crash from a process that had no part running carries no recorded state at all`() {
        assumeRecordedState(otelSdkMode)
        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            remoteConfig = noBackgroundPartsConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                source.onStateChange("no-part-value", clock.now())
                killProcess()
            },
        )
        closeDeadProcess()
        val crash = StoredNativeCrashData(
            sessionMetadata = null,
            crashMetadata = crashMetadata(),
            cachedCrashEnvelopeMetadata = null,
            nativeCrash = NativeCrashData(
                nativeCrashId = "no-part-crash",
                sessionPartId = "00000000000000000000000000000001",
                userSessionId = "00000000000000000000000000000002",
                timestamp = 0L,
                crash = "crash",
                symbols = null,
            ),
            partEnvelope = null,
            cachedCrashEnvelope = null,
        )

        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            remoteConfig = noBackgroundPartsConfig(),
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                source.onStateChange("new-process-value", clock.now())
            },
            assertAction = {
                val crashLog = nativeCrashLog()
                assertEquals(emptyList<String>(), crashLog.attributes.keys().filter { it.startsWith(AppStateKeys.STEM) })
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.isNativeCrash() }.single()
                assertEquals(emptyList<String>(), log.keys().filter { it.startsWith(AppStateKeys.STEM) })
            },
        )
    }

    @Test
    fun `when the native crash file cannot be read a log of the new process carries only the new process's values`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    repeat(12) { source.onStateChange("dead$it", clock.now()) }
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val crash = nativeCrashOf(deadPartId)

        runLaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = {
                crash.getCrashFile().createNewFile()
                fakeJniDelegate.addCrashRaw(crash.getCrashFile().absolutePath, "{ this is not a crash")
            },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("alive", clock.now())
                    embrace.logInfo("after the failed crash")
                }
            },
            assertAction = {
                val dead = getSessionEnvelopes(2, assertOrdering = false).deliveredAs(deadPartId).changeLog()
                val own = getDeliveredLogs(1) { it.body == "after the failed crash" }.single()
                assertEquals("alive", unpack(checkNotNull(own.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertTrue(checkNotNull(own.attr(AppStateKeys.SEQ)).toLong() < dead.listedChanges().last().seq)
                assertEquals(emptyList<String>(), own.attributes.keys().filter { it.startsWith(AppStateKeys.STALE) })
            },
            otelExportAssertion = {
                val own = awaitLogs(1) { it.bodyValue?.asString() == "after the failed crash" }.single()
                assertEquals("alive", own.str(AppStateKeys.VALUE + "test"))
                assertEquals(emptyList<String>(), own.keys().filter { it.startsWith(AppStateKeys.STALE) })
            },
        )
    }

    @Test
    fun `with recorded state on, a native crash log's Embrace copy has both the observed time and the crash time`() {
        assumeRecordedState(otelSdkMode)
        assertCrashObservedTime(recordedStateConfig())
    }

    @Test
    fun `with recorded state off, a native crash log's Embrace copy has both the observed time and the crash time`() {
        assertCrashObservedTime(RemoteConfig(pctMultiFilePersistenceEnabled = 100f))
    }

    @Test
    fun `an app exit record logged by the next launch carries no recorded state`() {
        assumeRecordedState(otelSdkMode)
        val exit = TestAeiData(ApplicationExitInfo.REASON_ANR, 0, "anr", "someTrace")
        runLaunch(
            setupAction = { setupFakeAeiData(listOf(exit.toAeiObject())) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("current", clock.now())
                    embrace.logInfo("control log")
                }
            },
            assertAction = {
                val exitLog = getDeliveredLogs(1) { it.isOfType(EmbType.System.Exit) }.single()
                assertEquals(emptyList<String>(), exitLog.attributes.keys().filter { it.startsWith(AppStateKeys.STEM) })
                assertEquals(emptyList<String>(), exitLog.attributes.keys().filter { it.startsWith(AppStateKeys.V1_STEM) })
                val control = getDeliveredLogs(1) { it.body == "control log" }.single()
                assertEquals("current", unpack(checkNotNull(control.attr(AppStateKeys.PACKED)))["test"]?.first)
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.str(EmbType.System.Exit.key) == EmbType.System.Exit.value }.single()
                assertEquals(emptyList<String>(), log.keys().filter { it.startsWith(AppStateKeys.STEM) })
            },
        )
    }

    @Test
    fun `a part recorded with the feature on is read by a launch with it off without a change log, and its directory goes`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    source.onStateChange("recorded", clock.now())
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        assertNotNull(journalOf(deadPartId))

        runLaunch(
            remoteConfig = recordedStateConfig().copy(pctStateV2Enabled = 0f),
            assertAction = {
                val dead = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId)
                assertNull(dead.changeLogOrNull())
                returnIfConditionMet(
                    desiredValueSupplier = { partDirectories(deadPartId) },
                    dataProvider = { partDirectories(deadPartId) },
                    condition = { it.isEmpty() },
                    errorMessageSupplier = { "the dead part's directory is still there: ${partDirectories(deadPartId)}" },
                )
            },
        )
    }

    @Test
    fun `a part recorded by a killed process with the feature off is delivered by a launch with it on without a change log`() {
        assumeRecordedState(otelSdkMode)
        var deadPartId = ""
        runLaunch(
            remoteConfig = recordedStateConfig().copy(pctStateV2Enabled = 0f),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    source.onStateChange("old-style", clock.now())
                    persistAfterOneInterval()
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        assertNull("no journal when the feature is off", journalOf(deadPartId))

        runLaunch(
            assertAction = {
                val dead = getSessionEnvelopes(1, assertOrdering = false).deliveredAs(deadPartId)
                assertNull(dead.changeLogOrNull())
                assertTrue(
                    "the old per-state span is delivered",
                    dead.data.spans.orEmpty().plus(dead.data.spanSnapshots.orEmpty())
                        .any { it.name == AppStateKeys.CHANGE_LOG_EVENT_PREFIX + "test" },
                )
                val partSpan = dead.findSessionPartSpan()
                assertNotNull("the part is completed", partSpan.endTimeNanos)
                assertNull(partSpan.attributes.value(AppStateKeys.TRUNCATED))
            },
        )
    }

    @Test
    fun `changes after the final part appear in no delivered change log or count of either launch`() {
        assumeRecordedState(otelSdkMode)
        val delivered = mutableListOf<Envelope<SessionPartPayload>>()
        runLaunch(
            remoteConfig = noBackgroundPartsConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("in-the-part", clock.now()) }
                repeat(5) {
                    clock.tick(100)
                    source.onStateChange("after-the-last-part", clock.now())
                }
            },
            assertAction = {
                delivered += getSessionEnvelopes(1)
                killProcess()
            },
        )
        closeDeadProcess()

        runLaunch(
            remoteConfig = noBackgroundPartsConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("second-launch", clock.now()) }
            },
            assertAction = { delivered += getSessionEnvelopes(1) },
        )

        assertEquals(2, delivered.size)
        delivered.forEach { part ->
            val changeLog = part.changeLog()
            assertEquals(emptyList<String>(), changeLog.listedChanges().filter { it.value == "after-the-last-part" }.map { it.value })
            // only the first value every state has before a part starts is outside a part
            assertEquals("1", changeLog.attr(AppStateKeys.NOT_IN_SESSION_COUNT + "test"))
            assertEquals(
                emptyList<String>(),
                changeLog.attributes.orEmpty().filter { it.data == "after-the-last-part" }.map { it.key.orEmpty() },
            )
        }
    }

    @Test
    fun `a change event still waiting for the replay worker when the process dies is never sent by the next launch`() {
        assumeRecordedState(otelSdkMode)
        runLaunch(
            setupAction = { getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession(endInBackground = false) {
                    source.onStateChange("held-back", clock.now())
                    persistAfterOneInterval()
                    killProcess()
                }
            },
            otelExportAssertion = {
                awaitLogs(0) { it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "held-back" }
            },
        )
        closeDeadProcess()

        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("sent-by-new-process", clock.now()) }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "sent-by-new-process" }
                awaitLogs(0) { it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "held-back" }
            },
        )
    }

    @Test
    fun `reporting a change writes nothing on the reporting thread, and a part's change journal appears once the worker runs`() {
        assumeRecordedState(otelSdkMode)
        val persistence = Worker.Background.SessionPersistenceWorker
        runLaunch(
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                val worker = testRule.setup.getFakedWorkerExecutor(persistence)
                recordSession {
                    val journal = checkNotNull(journalOf(activePartId()))
                    worker.blockingMode = true
                    val before = journal.length()
                    repeat(5) { source.onStateChange("blocked$it", clock.now()) }
                    assertEquals("nothing is written while the worker waits", before, journal.length())
                    worker.runCurrentlyBlocked()
                    assertTrue("the changes are written once the worker runs", journal.length() > before)
                    worker.blockingMode = false
                }

                // the next part starts with the worker held, so its journal is created only when the worker runs
                worker.blockingMode = true
                recordSession {
                    val partId = activePartId()
                    assertNull("no journal for the new part before the worker runs", journalOf(partId))
                    source.onStateChange("in the new part", clock.now())
                    assertNull(journalOf(partId))
                    worker.runCurrentlyBlocked()
                    assertNotNull("the journal exists once the worker has run", journalOf(partId))
                }
                worker.runCurrentlyBlocked()
                worker.blockingMode = false
            },
            assertAction = {
                getSessionEnvelopes(2, assertOrdering = false)
            },
        )
    }

    private fun assertCrashObservedTime(remoteConfig: RemoteConfig) {
        var deadPartId = ""
        val crashTimeMs = 5_000L
        runLaunch(
            remoteConfig = remoteConfig,
            instrumentedConfig = nativeCrashConfig,
            testCaseAction = {
                recordSession(endInBackground = false) {
                    deadPartId = activePartId()
                    killProcess()
                }
            },
        )
        closeDeadProcess()
        val crash = nativeCrashOf(deadPartId, crashTimeMs)

        runLaunch(
            remoteConfig = remoteConfig,
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            assertAction = {
                val crashLog = nativeCrashLog()
                val observed = checkNotNull(crashLog.attr(AppStateKeys.OBSERVED_TIME)).toLong()
                assertEquals("the log carries the crash's own time", crashTimeMs * 1_000_000L, crashLog.timeUnixNano)
                assertNotEquals(crashLog.timeUnixNano, observed)
                assertTrue("the moment it was logged is later than the crash", observed > checkNotNull(crashLog.timeUnixNano))
            },
        )
    }

    private fun runLaunch(
        remoteConfig: RemoteConfig = recordedStateConfig(),
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit = {},
        otelExportAssertion: EmbraceOtelExportAssertionInterface.() -> Unit = {},
    ) {
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            instrumentedConfig = instrumentedConfig,
            setupAction = setupAction,
            testCaseAction = testCaseAction,
            assertAction = assertAction,
            otelExportAssertion = otelExportAssertion,
        )
    }

    private fun noBackgroundPartsConfig() = recordedStateConfig(
        RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
    )

    /**
     * Ends the process that has run: its workers' pending writes are lost, and the next launch starts from what is on disk.
     */
    private fun closeDeadProcess() {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        // the next launch reads the config its test persists, not the binary copy this process's config fetch left
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        File(testSdkStorage(ctx).dir(SdkDir.REMOTE_CONFIG).toFile(), PersistedConfig.CACHED_CONFIG_FILE_NAME).delete()
    }

    private fun killProcess() {
        killedWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    private fun persistAfterOneInterval() {
        testRule.setup.getClock().tick(WRITE_INTERVAL_MS)
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    private fun EmbraceActionInterface.activePartId(): String =
        testRule.services.sessionIdsProvider.getActiveSessionIds().sessionPartId

    private fun List<Envelope<SessionPartPayload>>.deliveredAs(partId: String): Envelope<SessionPartPayload> = single {
        it.findSessionPartSpan().attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) == partId
    }

    private fun EmbracePayloadAssertionInterface.nativeCrashLog(): Log =
        getDeliveredLogs(1) { it.isOfType(EmbType.System.NativeCrash) }.single()

    private fun Log.isOfType(type: EmbType): Boolean = attr(type.key) == type.value

    private fun OtelJavaLogRecordData.isNativeCrash(): Boolean =
        str(EmbType.System.NativeCrash.key) == EmbType.System.NativeCrash.value

    private fun partDirectories(partId: String? = null): List<File> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = testSdkStorage(ctx).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        return root.listFiles().orEmpty().filter { dir ->
            val parsed = SessionPartDirectory.fromDirName(dir.name)
            dir.isDirectory && parsed != null && (partId == null || parsed.sessionPartId == partId)
        }
    }

    private fun journalOf(partId: String): File? =
        partDirectories(partId).map { File(it, JOURNAL_FILE) }.firstOrNull { it.exists() }

    /**
     * Puts a record of a kind no reader knows after the first [wholeRecords] records of the journal, ahead of the rest.
     */
    private fun insertUndecodableRecordAfter(
        journal: File,
        wholeRecords: Int,
        body: ByteArray = byteArrayOf(0x7F, 0x7F, 0x7F),
    ) {
        val bytes = journal.readBytes()
        var pos = HEADER_BYTES
        repeat(wholeRecords) { pos += LENGTH_BYTES + ByteBuffer.wrap(bytes, pos, LENGTH_BYTES).int }
        val garbled = ByteBuffer.allocate(LENGTH_BYTES).putInt(body.size).array() + body
        journal.writeBytes(bytes.copyOfRange(0, pos) + garbled + bytes.copyOfRange(pos, bytes.size))
    }

    private fun crashMetadata() = StoredTelemetryMetadata(
        timestamp = 0L,
        uuid = "EB96C6A8AF09449A8547C7703CE6BDAE",
        processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
        envelopeType = SupportedEnvelopeType.CRASH,
        complete = false,
        payloadType = PayloadType.NATIVE_CRASH,
    )

    /**
     * A native crash of the process that died in the part [partId], found by the next launch by that part id.
     */
    private fun nativeCrashOf(partId: String, crashTimeMs: Long = 0L): StoredNativeCrashData {
        val dir = checkNotNull(partDirectories(partId).singleOrNull()?.let { SessionPartDirectory.fromDirName(it.name) })
        return StoredNativeCrashData(
            sessionMetadata = null,
            crashMetadata = crashMetadata().copy(timestamp = crashTimeMs),
            cachedCrashEnvelopeMetadata = null,
            nativeCrash = NativeCrashData(
                nativeCrashId = "dead-process-crash",
                sessionPartId = dir.sessionPartId,
                userSessionId = dir.userSessionId,
                timestamp = crashTimeMs,
                crash = "crash",
                symbols = null,
            ),
            partEnvelope = null,
            cachedCrashEnvelope = null,
        )
    }

    internal companion object {
        private const val JOURNAL_FILE = "state_journal.bin"
        private const val HEADER_BYTES = 5
        private const val LENGTH_BYTES = 4
        private const val WRITE_INTERVAL_MS = 10_000L

        private val persistenceWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        private val killedWorkers = persistenceWorkers + Worker.Background.StateReplayWorker

        private val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
