package io.embrace.android.embracesdk.testcases.persistence

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.findEventsOfType
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.getUserSessionPartIndex
import io.embrace.android.embracesdk.assertions.isBackgroundOnlyPart
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionProperty
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.TimeUnit

/**
 * Verifies what the next launch delivers for a foreground session part that its process died in,
 * under both persistence modes.
 *
 * Both modes end the part at the last time it was persisted, which the process had to be alive to do.
 * The single-file mode stores a snapshot of the part on every periodic cache tick, whether or not
 * anything changed, so the part ends within one interval of the death of the process. The multi-file
 * mode writes only when something changes, so it ends the part up to one write interval after the last
 * change, whether the change records a time of its own, such as a breadcrumb, or not, such as a session
 * property: there, a user idle in the foreground before a kill does not lengthen the session.
 *
 * These tests pin down what each mode persisted before the process died, and that the delivered end
 * follows from it. The rules that pick the end from a part's data are covered by SessionPartResurrectorTest.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class DeadSessionPartParityTest(
    private val persistenceMode: PersistenceMode,
    otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.PersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.PersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
        }
    }

    @Test
    fun `a part ends when a breadcrumb added last was persisted`() {
        var breadcrumbMs = 0L
        var lastWriteMs = 0L
        killActiveSessionPart {
            clock.tick(5_000)
            breadcrumbMs = clock.now()
            embrace.addBreadcrumb("last-thing-the-user-did")
            persistAfterOneInterval()
            lastWriteMs = clock.now()
        }
        relaunch {
            assertEquals(listOf(breadcrumbMs), deliveredBreadcrumbTimesMs())
            assertDeliveredPartEnd(multiFileEndMs = lastWriteMs, singleFileEndMs = lastWriteMs)
        }
    }

    @Test
    fun `a part ends when a session property updated last was persisted`() {
        var breadcrumbMs = 0L
        var lastWriteMs = 0L
        killActiveSessionPart {
            clock.tick(5_000)
            breadcrumbMs = clock.now()
            embrace.addBreadcrumb("last-thing-the-user-did")
            persistAfterOneInterval()

            clock.tick(10_000)
            embrace.addUserSessionProperty("late", "value", PropertyScope.UserSession)
            persistAfterOneInterval()
            lastWriteMs = clock.now()
        }
        relaunch {
            assertEquals(listOf(breadcrumbMs), deliveredBreadcrumbTimesMs())
            assertEquals("value", deliveredSessionSpan().getSessionProperty("late"))
            assertDeliveredPartEnd(multiFileEndMs = lastWriteMs, singleFileEndMs = lastWriteMs)
        }
    }

    @Test
    fun `an idle stretch before the kill moves the end only under the single-file mode`() {
        var lastWriteMs = 0L
        var lastTickMs = 0L
        killActiveSessionPart {
            clock.tick(5_000)
            embrace.addBreadcrumb("last-thing-the-user-did")
            persistAfterOneInterval()
            lastWriteMs = clock.now()

            repeat(3) {
                persistAfterOneInterval()
            }
            lastTickMs = clock.now()
        }
        relaunch {
            assertDeliveredPartEnd(multiFileEndMs = lastWriteMs, singleFileEndMs = lastTickMs)
        }
    }

    @Test
    fun `a change whose write never ran does not move the end`() {
        var firstTickMs = 0L
        killActiveSessionPart {
            firstTickMs = clock.now()
            clock.tick(5_000)
            embrace.addBreadcrumb("last-thing-the-user-did")
        }
        relaunch {
            assertEquals(emptyList<Long>(), deliveredBreadcrumbTimesMs())
            assertDeliveredPartEnd(singleFileEndMs = firstTickMs)
        }
    }

    @Test
    fun `a native crash in the part the process died in is attached to it during the next launch`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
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
            val sessionPartSpan = getSessionEnvelopes(1).single().findSessionPartSpan()
            assertEquals(crash.nativeCrashId, sessionPartSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            assertEquals(deadPart.sessionPartId, crashLog.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
        }
    }

    @Test
    fun `a part the process died in soon after reaching the foreground is delivered and continued as a foreground session`() {
        lateinit var deadPart: SessionIdsSnapshot
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                awaitPersistedUserSession()
                recordSession(endInBackground = false) {
                    deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                }
                killProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
        relaunch(testCaseAction = { recordSession() }) {
            val foregroundParts = getSessionEnvelopes(2, assertOrdering = false)
            val resurrected = foregroundParts.single { it.getSessionPartId() == deadPart.sessionPartId }
            assertFalse(resurrected.isBackgroundOnlyPart())
            val next = foregroundParts.single { it != resurrected }
            assertEquals(deadPart.userSessionId, next.getUserSessionId())
            // the next launch starts in the background, so its background part takes the index after the dead part's
            // and its foreground part the one after that
            val deadPartIndex = checkNotNull(resurrected.getUserSessionPartIndex()).toInt()
            assertEquals((deadPartIndex + 2).toString(), next.getUserSessionPartIndex())
        }
    }

    @Test
    fun `a part the process died in soon after returning to the foreground does not share its index with the next launch's parts`() {
        lateinit var deadPart: SessionIdsSnapshot
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                awaitPersistedUserSession()
                recordSession()
                persistDueWrites()
                recordSession(endInBackground = false) {
                    deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                }
                killProcess()
            },
        )
        relaunch(testCaseAction = { recordSession() }) {
            val foregroundParts = getSessionEnvelopes(2, assertOrdering = false)
            val resurrected = foregroundParts.single { it.getSessionPartId() == deadPart.sessionPartId }
            val next = foregroundParts.single { it != resurrected }
            assertEquals(deadPart.userSessionId, next.getUserSessionId())
            val deadPartIndex = checkNotNull(resurrected.getUserSessionPartIndex()).toInt()
            assertEquals((deadPartIndex + 2).toString(), next.getUserSessionPartIndex())
        }
    }

    @Test
    fun `a user session ended manually just before the process dies is not continued by the next launch`() {
        lateinit var endedUserSessionId: String
        lateinit var deadPart: SessionIdsSnapshot
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                awaitPersistedUserSession()
                recordSession(endInBackground = false) {
                    endedUserSessionId = checkNotNull(embrace.currentUserSessionId)
                    persistDueWrites()
                    embrace.endUserSession()
                    deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                }
                killProcess()
            },
        )
        lateinit var restoredUserSessionId: String
        relaunch(
            // every launch's clock starts at the same time, and a session that starts after the launch reads as a clock mismatch
            setupAction = { fakeClock.tick(TimeUnit.MINUTES.toMillis(1)) },
            testCaseAction = { restoredUserSessionId = checkNotNull(embrace.currentUserSessionId) },
        ) {
            assertNotEquals(endedUserSessionId, restoredUserSessionId)
            assertEquals(deadPart.userSessionId, restoredUserSessionId)
        }
    }

    @Test
    fun `a restored background-only session the process died in soon after replacing it at the foreground is continued`() {
        // a process that dies in the background leaves the background-only session for the next launch to restore
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                awaitPersistedUserSession()
                testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                killProcess()
            },
        )
        // the next launch restores it in the background and replaces it with a new user session at the foreground
        lateinit var deadPart: SessionIdsSnapshot
        relaunch(
            testCaseAction = {
                recordSession(endInBackground = false) {
                    deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                }
                killProcess()
            },
        ) {}
        relaunch(
            // every launch's clock starts at the same time, and a session that starts after the launch reads as a clock mismatch
            setupAction = { fakeClock.tick(TimeUnit.MINUTES.toMillis(1)) },
            testCaseAction = { recordSession() },
        ) {
            val foregroundParts = getSessionEnvelopes(2, assertOrdering = false)
            val resurrected = foregroundParts.single { it.getSessionPartId() == deadPart.sessionPartId }
            assertFalse(resurrected.isBackgroundOnlyPart())
            val next = foregroundParts.single { it != resurrected }
            assertEquals(deadPart.userSessionId, next.getUserSessionId())
            val deadPartIndex = checkNotNull(resurrected.getUserSessionPartIndex()).toInt()
            assertEquals((deadPartIndex + 2).toString(), next.getUserSessionPartIndex())
        }
    }

    @Test
    fun `a part the process died in before reaching the foreground is delivered as background-only`() {
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                awaitPersistedUserSession()
                testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).runCurrentlyBlocked()
                killProcess()
            },
        )
        relaunch {
            assertTrue(getSessionEnvelopes(1, ProcessState.Background).single().isBackgroundOnlyPart())
        }
    }

    @Test
    fun `a process that dies inside the background-startup window with capture off leaves no user session for the next foreground`() {
        var userSessionIdBeforeKill: String? = null
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(backgroundActivityEnabled = false),
            testCaseAction = {
                userSessionIdBeforeKill = embrace.currentUserSessionId
                persistAllWrites()
                killProcess()
            },
        )
        relaunch(
            remoteConfig = remoteConfig(backgroundActivityEnabled = false),
            testCaseAction = { recordSession() },
        ) {
            assertEquals("", userSessionIdBeforeKill)
            assertNull(testRule.services.sessionOrchestrator.userSessionRestoreDecision)
            // the dead process left no part to resurrect, so the next launch delivers its own foreground part alone
            assertEquals("1", getSingleSessionEnvelope().getUserSessionPartIndex())
            assertEquals(0, getSessionEnvelopes(0, ProcessState.Background).size)
        }
    }

    @Test
    fun `a process that dies inside the background-startup window with capture off leaves no user session for a next launch with capture on`() {
        var userSessionIdBeforeKill: String? = null
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(backgroundActivityEnabled = false),
            testCaseAction = {
                userSessionIdBeforeKill = embrace.currentUserSessionId
                persistAllWrites()
                killProcess()
            },
        )
        relaunch(
            remoteConfig = remoteConfig(backgroundActivityEnabled = true),
            testCaseAction = { recordSession() },
        ) {
            assertEquals("", userSessionIdBeforeKill)
            assertNull(testRule.services.sessionOrchestrator.userSessionRestoreDecision)
            assertTrue(getSingleSessionEnvelope().getUserSessionId().isNotEmpty())
        }
    }

    @Test
    fun `every part left by processes that died before resurrecting anything is delivered by the next launch`() {
        val deadProcesses = 3
        val deadPartIds = (1..deadProcesses).map { process ->
            if (process > 1) {
                testRule.services.networkConnectivityService.close()
                testRule.services.otelSdkConfig.close()
                testRule.services.workerThreadPool.close()
            }
            lateinit var deadPart: SessionIdsSnapshot
            killActiveSessionPart(killBeforeResurrection = true) {
                deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            }
            deadPart.sessionPartId
        }

        relaunch {
            val deliveredPartIds = getSessionEnvelopes(deadProcesses).map { envelope ->
                envelope.findSessionPartSpan().attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
            }
            assertEquals(deadPartIds.toSet(), deliveredPartIds.toSet())
        }
    }

    /**
     * Records a foreground part that the process dies in the middle of some time after [action] runs in it
     * during which nothing happens. If [killBeforeResurrection], the process dies before it resurrects
     * anything an earlier process left, like in an app crash early in startup.
     */
    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        killBeforeResurrection: Boolean = false,
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig(),
            setupAction = {
                if (killBeforeResurrection) {
                    getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = true
                }
            },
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
     * Starts the next process, which delivers the part the previous one died in, and runs
     * [assertAction] against what it delivers.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = remoteConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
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
            testCaseAction = testCaseAction,
            assertAction = assertAction,
        )
    }

    /**
     * Asserts the delivered part's session span ended at [multiFileEndMs] under the multi-file mode and at
     * [singleFileEndMs] under the single-file mode. Null means when the span started, as nothing was
     * persisted after the part started.
     */
    private fun EmbracePayloadAssertionInterface.assertDeliveredPartEnd(
        multiFileEndMs: Long? = null,
        singleFileEndMs: Long? = null,
    ) {
        val sessionSpan = deliveredSessionSpan()
        val startMs = sessionSpan.startTimeNanos?.nanosToMillis()
        val expectedEndMs = when (persistenceMode) {
            PersistenceMode.SingleFile -> singleFileEndMs ?: startMs
            PersistenceMode.MultiFile -> multiFileEndMs ?: startMs
        }
        assertEquals(expectedEndMs, sessionSpan.endTimeNanos?.nanosToMillis())
    }

    /**
     * The session span of the one part the next launch delivered.
     */
    private fun EmbracePayloadAssertionInterface.deliveredSessionSpan(): Span =
        getSessionEnvelopes(1).single().findSessionPartSpan()

    /**
     * When each breadcrumb the delivered part holds was added, which shows whether it was persisted.
     */
    private fun EmbracePayloadAssertionInterface.deliveredBreadcrumbTimesMs(): List<Long> =
        deliveredSessionSpan().findEventsOfType(EmbType.System.Breadcrumb).map { checkNotNull(it.timestampNanos).nanosToMillis() }

    /**
     * Lets one write interval pass and runs the writes due by then, so both modes persist what
     * changed: the multi-file mode's debounced writes and the single-file mode's periodic cache tick.
     */
    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(WRITE_INTERVAL_MS)
        persistDueWrites()
    }

    /**
     * Waits until the user session the SDK started in the background is written, with the background-only value it is
     * persisted with until classified. A first launch holds state writes until its install state migration finishes,
     * at a time the test doesn't control, and the write is delayed if the store has already written once.
     */
    private fun EmbraceActionInterface.awaitPersistedUserSession() {
        clock.tick(FilePersistedSdkStateStore.WRITE_DELAY_MS)
        val worker = testRule.setup.getFakedWorkerExecutor(Worker.Background.PersistenceWorker)
        waitUntilConditionMet(
            waitTimeMs = 5_000,
            dataProvider = {
                worker.runCurrentlyBlocked()
                runCatching { testRule.setup.readPersistedSdkStateProto().user_session }.getOrNull()
            },
            condition = { it != null },
        )
    }

    /**
     * Writes all the state a dying process would have persisted, so a test can assert what it didn't. A first launch holds
     * state writes until its install state migration finishes, which its first write follows, and later writes wait out the
     * store's delay.
     */
    private fun EmbraceActionInterface.persistAllWrites() {
        val worker = testRule.setup.getFakedWorkerExecutor(Worker.Background.PersistenceWorker)
        waitUntilConditionMet(
            waitTimeMs = 5_000,
            dataProvider = {
                worker.runCurrentlyBlocked()
                runCatching { testRule.setup.readPersistedSdkStateProto() }.getOrNull()
            },
            condition = { it != null },
        )
        clock.tick(FilePersistedSdkStateStore.WRITE_DELAY_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    /**
     * Kills the process: every write still waiting on a debounce or a cache tick dies with it.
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

    private fun remoteConfig() = remoteConfig(backgroundActivityEnabled = true)

    private fun remoteConfig(backgroundActivityEnabled: Boolean) = RemoteConfig(
        pctMultiFilePersistenceEnabled = persistenceMode.pctEnabled,
        backgroundActivityConfig = BackgroundActivityRemoteConfig(if (backgroundActivityEnabled) 100f else 0f),
    )

    /**
     * Store a native crash that happened at [nowMs] using [crash] as the backing data.
     */
    private fun storedNativeCrash(crash: NativeCrashData, nowMs: Long) = StoredNativeCrashData(
        sessionMetadata = null,
        crashMetadata = StoredTelemetryMetadata(
            timestamp = nowMs,
            uuid = "EB96C6A8AF09449A8547C7703CE6BDAE",
            processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.NativeCrash,
        ),
        cachedCrashEnvelopeMetadata = null,
        nativeCrash = crash,
        partEnvelope = null,
        cachedCrashEnvelope = null,
    )

    internal companion object {
        private const val WRITE_INTERVAL_MS = DEFAULT_PERIODIC_CACHE_INTERVAL_MS

        private val persistenceWorkers = listOf(
            Worker.Background.PersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        private val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
