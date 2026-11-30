package io.embrace.android.embracesdk.testcases.state

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.KeyedStateDataSource
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.fixtures.fakeCachedSessionStoredTelemetryMetadata
import io.embrace.android.embracesdk.fixtures.fakeNativeCrashStoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.actions.createStoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.RandomAccessFile

/**
 * Relaunch behaviour: what app state data gets delivered for a part interrupted by process death, based on its leftover files.
 */
@Config(shadows = [ShadowActivityManager::class])
@RunWith(RobolectricTestRunner::class)
internal class StateV2ProcessDeathTest {

    private val serializer = TestPlatformSerializer()
    private val symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content"))
    private val nativeCrashConfig = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
        symbols = symbols,
    )

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        stateV2Setup().apply { getFakeErrorHandler().throwOnSdkError = false }
    }

    @Test
    fun `a killed part is delivered with the changes that were written and its running spans get the last number`() {
        var highest = 0L
        killInPart {
            // one span is dated ahead of every state value, so it has no number for its start
            embrace.createSpan("left running, dated early")?.start(clock.now() - BEFORE_ANY_VALUE_MS)
            // another is dated further back than the SDK can still place once enough changes have gone by
            val longAgo = clock.now()
            clock.tick(10)
            val keyed = findDataSource<KeyedStateDataSource>()
            repeat(MORE_CHANGES_THAN_ARE_KEPT) {
                keyed.onStateChange("k$it", clock.now())
                clock.tick(1)
            }
            embrace.createSpan("left running, too old to place")?.start(longAgo)
            reportTestState("a")
            embrace.startSpan("left running")
            reportTestState("b")
            reportTestState("c")
            highest = testRule.stateSequence()
            embrace.startSpan("started last")
        }
        relaunch {
            val part = getSingleSessionEnvelope()
            val changeLog = part.changeLog()
            assertEquals("true", changeLog.attr(TRUNCATED))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attr("emb.error_code"))
            assertEquals("true", changeLog.attr("emb.private"))

            // an unbroken run from where the part opened
            val numbers = checkNotNull(changeLog.events).map { it.sequence() }
            val opensAt = checkNotNull(changeLog.attr(INITIAL_SEQ)).toLong()
            assertEquals((opensAt + 1..highest).toList(), numbers)
            assertEquals(listOf("a", "b", "c"), changeLog.valuesOf("test"))

            // what is only known once a part ends is not there
            val onlyKnownAtTheEnd = listOf("emb.app.state.dropped", "emb.app.state.final")
            assertTrue(changeLog.stateAttributes().keys.none { key -> onlyKnownAtTheEnd.any(key::startsWith) })

            // spans that were still open get the journal's highest sequence number as their end
            val left = part.span("left running")
            assertEquals(Span.Status.ERROR, left.status)
            assertEquals(highest.toString(), left.attr(END_SEQ))
            assertEquals((highest - 2).toString(), left.attr(SEQ))
            assertEquals(highest.toString(), checkNotNull(part.getSessionPartSpan()).attr(END_SEQ))
            // unless it started at that number, in which case nothing is known to have changed under it
            val last = part.span("started last")
            assertEquals(highest.toString(), last.attr(SEQ))
            assertNull(last.attr(END_SEQ))
            // the two with no number for their start get the same end as the others
            listOf("left running, dated early", "left running, too old to place").forEach { name ->
                val unplaced = part.span(name)
                assertNull(name, unplaced.attr(SEQ))
                assertEquals(name, highest.toString(), unplaced.attr(END_SEQ))
            }
        }
    }

    @Test
    fun `a journal whose last entry was cut short part way is read up to the entry before it`() {
        killInPart {
            reportTestState("a")
            reportTestState("b")
            reportTestState("c")
        }
        val journal = journalFile()
        RandomAccessFile(journal, "rw").use { it.setLength(journal.length() - 3) }
        relaunch {
            val changeLog = getSingleSessionEnvelope().changeLog()
            assertEquals(listOf("a", "b"), changeLog.valuesOf("test"))
            assertEquals("true", changeLog.attr(TRUNCATED))
            val numbers = checkNotNull(changeLog.events).map { it.sequence() }
            assertEquals((numbers.first()..numbers.last()).toList(), numbers)
        }
    }

    @Test
    fun `a killed part still names each limit it reached`() {
        killInPart {
            repeat(103) { reportTestState("v$it") }
        }
        relaunch {
            val changeLog = getSingleSessionEnvelope().changeLog()
            assertEquals("true", changeLog.attr(TRUNCATED))
            assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
            assertEquals(100, changeLog.valuesOf("test").size)
            assertNull(changeLog.attr("emb.app.state.dropped_count.test"))
            assertNull(changeLog.attr("emb.app.state.dropped_changes"))
            assertNull(changeLog.attr("emb.app.state.final_value.test"))
        }
    }

    @Test
    fun `a part that crashed in the JVM is delivered whole`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    repeat(103) { reportTestState("v$it") }
                    simulateJvmUncaughtException(RuntimeException("Boom!"))
                }
            },
        )
        tearDown()
        relaunch {
            val changeLog = getSingleSessionEnvelope().changeLog()
            assertNull(changeLog.attr(TRUNCATED))
            assertEquals(Span.Status.UNSET, changeLog.status)
            assertEquals(100, changeLog.valuesOf("test").size)
            assertEquals("3", changeLog.attr("emb.app.state.dropped_count.test"))
            assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
            assertEquals("v102", changeLog.attr("emb.app.state.final_value.test"))
        }
    }

    @Test
    fun `the native crash log gets the values the crashed process ended with and flags a state that hit its limit`() {
        val exporter = FakeLogRecordExporter()
        var highest = 0L
        killInPart(nativeCrashConfig) {
            reportTestState(MadeUpValue("made-up"))
            repeat(103) { reportTestState("v$it") }
            highest = testRule.stateSequence()
        }
        val crash = crashMatching(deadPart())
        testRule.runTest(
            instrumentedConfig = nativeCrashConfig,
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                recordSession {
                    reportTestState("of the new process")
                    embrace.logMessage("new process", Severity.INFO)
                }
            },
            assertAction = {
                val changeLog = getSessionEnvelopes(2).map { it.changeLog() }.single { it.attr(TRUNCATED) == "true" }
                val logs = getLogEnvelopes(2, false).flatMap { it.getLogs { true } }
                val crashLog = logs.single { it.attr("emb.type") == EmbType.System.NativeCrash.value }

                // the last value the journal lists for each state, and the highest number it holds
                val stamped = unpackStates(checkNotNull(crashLog.attr(PACKED)))
                assertEquals("v98", stamped["test"])
                assertEquals(changeLog.valuesAt(Long.MAX_VALUE).keys, stamped.keys)
                // the last number its journal mentions is that of the first change the limit kept out, three before the last
                assertEquals((highest - 3).toString(), crashLog.attr(SEQ))
                assertTrue(checkNotNull(crashLog.attr(PACKED)).contains("screen-automatic="))

                // the limited state is flagged as possibly outdated
                assertEquals("true", crashLog.attr("emb.app.state.stale.test"))
                assertNull(crashLog.attr("emb.app.state.stale.network"))

                // an app's own receiver gets the same in the plain form
                val exported = exporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
                assertEquals("v98", exported.attributes["emb.app.state.value.test"])
                assertEquals(highest - 3, exported.attributes[SEQ])
                assertEquals(true, exported.attributes["emb.app.state.stale.test"])
                assertFalse(exported.attributes.containsKey(PACKED))

                // the crash's own time is on the record and the moment this launch wrote it is beside it: in the record's second
                // time field for the app, and in an attribute for the payload, which has only the one time
                assertTrue(checkNotNull(exported.observedTimestamp) > checkNotNull(exported.timestamp))
                assertEquals(exported.observedTimestamp.toString(), crashLog.attr("emb.observed_time_unix_nano"))
                assertEquals(exported.timestamp, crashLog.timeUnixNano)

                // logs of the current process are unaffected by the earlier process's values
                val own = logs.single { it.body == "new process" }
                assertEquals("of the new process", unpackStates(checkNotNull(own.attr(PACKED)))["test"])
                assertNull(own.attr("emb.app.state.stale.test"))
            },
        )
    }

    @Test
    fun `a native crash without a matching part directory gets no state attributes`() {
        val crash = createStoredNativeCrashData(
            serializer = serializer,
            resourceFixtureName = "native_crash_1.txt",
            crashMetadata = fakeNativeCrashStoredTelemetryMetadata,
            sessionMetadata = fakeCachedSessionStoredTelemetryMetadata,
        ).copy(sessionMetadata = null, partEnvelope = null)
        val exporter = FakeLogRecordExporter()
        testRule.runTest(
            instrumentedConfig = nativeCrashConfig,
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = { setupFakeNativeCrash(serializer, crash) },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("new process", Severity.INFO)
                }
            },
            assertAction = {
                val logs = getLogEnvelopes(2, false).flatMap { it.getLogs { true } }
                val crashLog = logs.single { it.attr("emb.type") == EmbType.System.NativeCrash.value }
                assertTrue(crashLog.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
                assertNotNull(logs.single { it.body == "new process" }.attr(PACKED))

                val exported = exporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
                assertTrue(exported.attributes.keys.none { it.startsWith("emb.app.state.") })
            },
        )
    }

    @Test
    fun `exit info logs get no state attributes`() {
        val exit = TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "someJvmCrashDetails")
        val exporter = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = { setupFakeAeiData(listOf(exit.toAeiObject())) },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("new process", Severity.INFO)
                }
            },
            assertAction = {
                val logs = getLogEnvelopes(2, false).flatMap { it.getLogs { true } }
                val exitRecord = logs.single { it.attr("emb.type") == EmbType.System.Exit.value }
                assertTrue(exitRecord.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
                // nor any of the older model's per-state keys, which the newer model retires from every log
                assertTrue(exitRecord.attributes.orEmpty().none { it.key?.startsWith("emb.state.") == true })
                assertNotNull(logs.single { it.body == "new process" }.attr(PACKED))

                // an app's own receiver gets it with no state either
                val exported = exporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.Exit.value }
                assertTrue(exported.attributes.keys.none { it.startsWith("emb.app.state.") })
            },
        )
    }

    @Test
    fun `with the switch off at relaunch the dead part is delivered without the change list and its journal file is deleted`() {
        killInPart {
            reportTestState("a")
            embrace.startSpan("left running")
            reportTestState("b")
        }
        assertTrue(journalFile().exists())
        forgetCachedRemoteConfig()
        relaunch(stateV2RemoteConfig(pctStateV2 = 0f)) {
            assertFalse(testRule.services.configService.stateV2Enabled)
            val part = getSingleSessionEnvelope()
            assertNull(part.changeLogOrNull())
            // the part's spans keep numbers that nothing in the payload resolves, and the one left running gets no end
            val left = part.span("left running")
            assertNotNull(left.attr(SEQ))
            assertNull(left.attr(END_SEQ))
            assertTrue(sessionPartDirs().isEmpty())
        }
    }

    @Test
    fun `a launch with the newer state model on completes a dead part of the older one as before`() {
        killInPart(config = stateV2RemoteConfig(pctStateV2 = 0f)) {
            reportTestState("a")
        }
        assertFalse(journalFile().exists())
        forgetCachedRemoteConfig()
        relaunch {
            assertTrue(testRule.services.configService.stateV2Enabled)
            val part = getSingleSessionEnvelope()
            assertNull(part.changeLogOrNull())
            val stateSpan = part.span("emb-state-test")
            assertEquals(Span.Status.ERROR, stateSpan.status)
            assertTrue(part.data.spans.orEmpty().none { it.stateAttributes().isNotEmpty() })
        }
    }

    @Test
    fun `an unreadable journal is skipped and tallied and the part goes out regardless`() {
        killInPart {
            reportTestState("a")
            embrace.startSpan("left running")
            reportTestState("b")
        }
        // a version this build does not know
        journalFile().writeBytes(byteArrayOf(0x08, 0x7F))
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = { recordSession { } },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val dead = parts.single { part -> part.data.spans.orEmpty().any { it.name == "left running" } }
                assertNull(dead.changeLogOrNull())
                assertNull(dead.span("left running").attr(END_SEQ))

                // the launch that could not read it says so in its own telemetry
                val own = checkNotNull(parts.single { it !== dead }.getSessionPartSpan())
                assertEquals("1", own.attr("emb.private.applied_limit.state_journal_unread.drop"))
            },
        )
    }

    @Test
    fun `a state change after the final part of a process never shows up after relaunch`() {
        var countInFirstLaunch: String? = null
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("in the part")
                }
                reportTestState("after the last part")
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                countInFirstLaunch = changeLog.attr(NOT_IN_PART_COUNT)
                assertFalse(changeLog.valuesOf("test").contains("after the last part"))
            },
        )
        tearDown()
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession { }
            },
            assertAction = {
                // the next launch delivers its own first part and nothing else, and that part counts what its own process did
                // before it, which is what the first launch's first part counted: the late change adds to no count
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals(countInFirstLaunch, changeLog.attr(NOT_IN_PART_COUNT))
                assertFalse(changeLog.valuesOf("test").contains("after the last part"))
                assertFalse(changeLog.stateAttributes().values.contains("after the last part"))
            },
        )
    }

    @Test
    fun `change events still queued when the process died are not replayed after relaunch`() {
        val exporter = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(FakeLogRecordExporter()) },
            testCaseAction = {
                recordSession(endInBackground = false) {
                    reportTestState("written, then handed over")
                    // from here on entries reach the disk but the worker that hands events over never runs again
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker).blockingMode = true
                    reportTestState("written, never handed over")
                }
                kill()
            },
        )
        relaunch(exporter = exporter) {
            val changeLog = getSingleSessionEnvelope().changeLog()
            assertEquals(listOf("written, then handed over", "written, never handed over"), changeLog.valuesOf("test"))
            assertTrue(exporter.exportedLogs.none { it.attributes["emb.app.state.new_value"] == "written, never handed over" })
        }
    }

    /**
     * Runs [action] in a foreground part and then kills the process without ending the part.
     */
    private fun killInPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        config: RemoteConfig = stateV2RemoteConfig(),
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = config,
            testCaseAction = {
                recordSession(endInBackground = false, action = action)
                kill()
            },
        )
    }

    private fun kill() {
        // the fake runs the writes still waiting on a debounce as it shuts down, as a process that lived a little longer would
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).shutdown()
        tearDown()
    }

    /**
     * Lets go of what the process held, so that the next launch reads storage from scratch.
     */
    private fun tearDown() {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
    }

    /**
     * Starts the next process, which delivers what the previous one left.
     */
    private fun relaunch(
        config: RemoteConfig = stateV2RemoteConfig(),
        exporter: FakeLogRecordExporter? = null,
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.runTest(
            persistedRemoteConfig = config,
            setupAction = setupAction,
            preSdkStartAction = { exporter?.let(embrace::addLogRecordExporter) },
            testCaseAction = {},
            assertAction = assertAction,
        )
    }

    /**
     * Removes the copy of the remote config the last process kept, so that the next launch reads the one the test gives it.
     */
    private fun forgetCachedRemoteConfig() {
        val storage = testSdkStorage(testRule.services.appContext)
        File(storage.dir(SdkDir.REMOTE_CONFIG).toFile(), PersistedConfig.CACHED_CONFIG_FILE_NAME).delete()
    }

    private fun sessionPartDirs(): List<File> = testRule.sessionPartDirs()

    private fun deadPart(): SessionPartDirectory = checkNotNull(SessionPartDirectory.fromDirName(sessionPartDirs().single().name))

    private fun journalFile(): File = File(sessionPartDirs().single(), "state_journal.pb")

    private fun crashMatching(dir: SessionPartDirectory): StoredNativeCrashData {
        val crash = createStoredNativeCrashData(
            serializer = serializer,
            resourceFixtureName = "native_crash_1.txt",
            crashMetadata = fakeNativeCrashStoredTelemetryMetadata.copy(
                userSessionId = dir.userSessionId,
                sessionPartId = dir.sessionPartId,
                processIdentifier = "",
            ),
            sessionMetadata = fakeCachedSessionStoredTelemetryMetadata.copy(
                userSessionId = dir.userSessionId,
                sessionPartId = dir.sessionPartId,
                processIdentifier = "",
            ),
        )
        return crash.copy(
            nativeCrash = crash.nativeCrash.copy(userSessionId = dir.userSessionId, sessionPartId = dir.sessionPartId),
        )
    }

    private fun Envelope<SessionPartPayload>.span(name: String): Span = checkNotNull(data.spans).single { it.name == name }

    private fun Span.valuesOf(state: String): List<String?> =
        checkNotNull(events).filter { it.stateName() == state }.map { it.attr("emb.app.state.new_value") }

    private companion object {
        const val BEFORE_ANY_VALUE_MS = 3_600_000L
        const val MORE_CHANGES_THAN_ARE_KEPT = 70
        const val PACKED = "emb.app.state.packed"
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val INITIAL_SEQ = "emb.app.state.initial_seq"
        const val TRUNCATED = "emb.app.state.truncated"
        const val NOT_IN_PART_COUNT = "emb.app.state.not_in_session_count.test"
    }
}
