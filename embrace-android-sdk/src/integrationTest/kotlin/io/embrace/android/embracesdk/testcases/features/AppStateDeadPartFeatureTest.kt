package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Verifies the state data a later launch delivers for a part whose process died, based on the files that process left
 * behind: the journal's contents, flagged as truncated, and never the state of the launch doing the reading.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateDeadPartFeatureTest(otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `a killed process's part delivers the changes journaled before the kill, flagged as truncated`() {
        killInSessionPart {
            reportTestState("written-1")
            embrace.startSpan("started-before-last-change")
            clock.tick(1)
            reportTestState("written-2")
            embrace.startSpan("started-after-last-change")
            persistSpanSnapshots()

            // from here on nothing is written: the process dies with this change still waiting for its worker
            holdWrites()
            reportTestState("never-written")
        }

        relaunch {
            val part = getSessionEnvelopes(1).single()
            val changeLog = part.changeLog()

            // the change log is flagged as truncated and finished like any other span that was open at process death
            assertEquals("true", changeLog.attr(TRUNCATED))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attr("emb.error_code"))
            val sessionSpan = part.findSessionPartSpan()
            assertEquals(sessionSpan.startTimeNanos, changeLog.startTimeNanos)
            assertEquals(sessionSpan.endTimeNanos, changeLog.endTimeNanos)

            // it lists an unbroken run of the changes from where it opens: every one that was written, and no other
            val listed = changeLog.changes(TEST_STATE).map { it.attr(NEW_VALUE) }
            assertEquals(listOf("written-1", "written-2"), listed)
            val openedAt = checkNotNull(changeLog.attr(INITIAL_SEQ)).toLong()
            assertEquals((1..changeLog.changes().size).map { openedAt + it }, changeLog.changes().map { it.seq() })
            assertNull(changeLog.attr("emb.app.state.dropped_changes"))

            // open spans from the dead process get the journal's highest sequence number as their end, unless they began at it
            val highest = changeLog.changes().last().seq()
            val before = part.findSpanByName("started-before-last-change")
            assertEquals(changeLog.changeTo(TEST_STATE, "written-1").seq().toString(), before.attr(SEQ))
            assertEquals(highest.toString(), before.attr(END_SEQ))
            val after = part.findSpanByName("started-after-last-change")
            assertEquals(highest.toString(), after.attr(SEQ))
            assertNull(after.attr(END_SEQ))
            assertEquals(highest.toString(), sessionSpan.attr(END_SEQ))
        }
    }

    @Test
    fun `a native crash log gets the state recorded by the dead process, not the next launch's`() {
        lateinit var deadPart: SessionIdsSnapshot
        killInSessionPart(nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            reportTestState("when-it-crashed")
        }
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )

        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)

            // the new process's own value of the state is the one its instrumentation starts with
            val stamped = unpack(checkNotNull(crashLog.attr(PACKED)))
            assertEquals("when-it-crashed", stamped[TEST_STATE])
            assertEquals(changeLog.changes().last().seq().toString(), crashLog.attr(SEQ))
            assertEquals(changeLog.valuesAt(changeLog.changes().last().seq()), stamped)
            assertTrue(crashLog.attributes.orEmpty().none { it.key.orEmpty().startsWith("emb.app.state.stale.") })
        }
    }

    @Test
    fun `when journaling is disabled, a launch delivers the dead part without a change log and deletes its journal`() {
        killInSessionPart {
            reportTestState("recorded")
            embrace.startSpan("left-running")
            persistSpanSnapshots()
        }
        assertTrue(journalFiles() > 0)

        relaunch(remoteConfig = appStateConfig(journaling = false)) {
            val part = getSessionEnvelopes(1).single()
            assertEquals(0, part.changeLogs().size)

            // its spans keep the numbers they were given, which nothing in the payload resolves, and get no end number
            val leftRunning = part.findSpanByName("left-running")
            assertTrue(checkNotNull(leftRunning.attr(SEQ)).toLong() > 0)
            assertNull(leftRunning.attr(END_SEQ))
            assertEquals(0, journalFiles())
        }
    }

    @Test
    fun `a part that ends in a crash the SDK can react to delivers every change and is not cut short`() {
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    reportTestState("before-crash-1")
                    reportTestState("before-crash-2")
                    simulateJvmUncaughtException(IllegalStateException("crash"))
                }
                shutDownProcess()
            },
        )

        relaunch {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertEquals(listOf("before-crash-1", "before-crash-2"), changeLog.changes(TEST_STATE).map { it.attr(NEW_VALUE) })
            assertNull(changeLog.attr(TRUNCATED))
        }
    }

    /**
     * Records a foreground part that the process dies in the middle of, after [action] runs in it.
     */
    private fun killInSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    action()
                }
                shutDownProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
    }

    /**
     * Starts the next process, which delivers the part the previous one died in, and runs [assertAction] against what it
     * delivers.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = appStateConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) = testRule.relaunch(
        instrumentedConfig = instrumentedConfig,
        remoteConfig = remoteConfig,
        setupAction = setupAction,
        assertAction = assertAction,
    )

    /**
     * Lets the delay on span snapshot writes pass and runs them, so that the spans still running are on the device.
     */
    private fun EmbraceActionInterface.persistSpanSnapshots() {
        clock.tick(SNAPSHOT_WRITE_DELAY_MS)
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).runCurrentlyBlocked()
    }

    private fun holdWrites() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
    }

    private fun shutDownProcess() = testRule.killProcess()

    private fun journalFiles(): Int = stateJournalFiles().size

    private fun EmbraceActionInterface.reportTestState(value: String) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    /**
     * Store a native crash that happened at [nowMs] using [crash] as the backing data.
     */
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

    internal companion object {
        private const val SNAPSHOT_WRITE_DELAY_MS = 2_000L

        private val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
