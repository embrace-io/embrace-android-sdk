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
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionProperty
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.blockMainThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
                Worker.Background.ThreadBlockageWatchdogWorker,
            ),
            threadBlockageWatchdogThread = Thread.currentThread(),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.ThreadBlockageWatchdogWorker).blockingMode = true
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
        val crash = nativeCrashIn(deadPart)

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

    @Test
    fun `a thread blockage in progress when the process died is delivered with its samples`() {
        var blockedMs = 0L
        var lastWriteMs = 0L
        killActiveSessionPart {
            blockedMs = clock.now()
            testRule.blockMainThread(samples = 30)
            persistAfterOneInterval()
            lastWriteMs = clock.now()
        }
        relaunch {
            deliveredBlockages().single().assertResurrected(blockedMs, lastWriteMs, samples = 30)
        }
    }

    @Test
    fun `a thread blockage in progress during a native crash is delivered with its samples`() {
        var blockedMs = 0L
        var lastWriteMs = 0L
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            blockedMs = clock.now()
            testRule.blockMainThread(samples = 30)
            persistAfterOneInterval()
            lastWriteMs = clock.now()
        }
        val crash = nativeCrashIn(deadPart)
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val crashId = deliveredSessionSpan().attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID)
            assertEquals(crash.nativeCrashId, crashId)
            deliveredBlockages().single().assertResurrected(blockedMs, lastWriteMs, samples = 30)
        }
    }

    @Test
    fun `only the longest completed thread blockages are delivered with samples`() {
        killActiveSessionPart {
            repeat(8) { blockThreadThenRespond(samples = 5 + it) }
            persistAfterOneInterval()
        }
        relaunch {
            assertBlockageSamples(0, 0, 0, 8, 9, 10, 11, 12)
        }
    }

    @Test
    fun `a short thread blockage that completed without samples is delivered with its duration`() {
        killActiveSessionPart {
            repeat(5) { blockThreadThenRespond(samples = 40 + it) }
            blockThreadThenRespond(samples = 5)
            persistAfterOneInterval()
        }
        relaunch {
            assertBlockageSamples(40, 41, 42, 43, 44, 0)
            val span = deliveredBlockages().last()
            assertEquals(1500L, (checkNotNull(span.endTimeNanos) - checkNotNull(span.startTimeNanos)).nanosToMillis())
            assertEquals(Span.Status.Unset, span.status)
        }
    }

    @Test
    fun `a thread blockage in progress is delivered without samples if it was shorter than the others`() {
        killActiveSessionPart {
            repeat(5) { blockThreadThenRespond(samples = 40 + it) }
            testRule.blockMainThread(samples = 5)
            persistAfterOneInterval()
        }
        relaunch {
            assertBlockageSamples(40, 41, 42, 43, 44, 0)
        }
    }

    @Test
    fun `a thread blockage whose samples were not persisted does not displace the samples of a shorter one`() {
        killActiveSessionPart {
            repeat(5) { blockThreadThenRespond(samples = 40 + it) }
            // not long enough to have samples when it is last sampled, but the longest by the time of the last write
            testRule.blockMainThread(samples = 30)
            persistAfterOneInterval()
        }
        relaunch {
            assertBlockageSamples(40, 41, 42, 43, 44, 0)
        }
    }

    @Test
    fun `a thread blockage in progress displaces the samples of a shorter one`() {
        killActiveSessionPart {
            repeat(5) { blockThreadThenRespond(samples = 40 + it) }
            testRule.blockMainThread(samples = 60)
            persistAfterOneInterval()
        }
        relaunch {
            assertBlockageSamples(0, 41, 42, 43, 44, 60)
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
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig(),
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

    private fun remoteConfig() = RemoteConfig(
        pctMultiFilePersistenceEnabled = persistenceMode.pctEnabled,
        backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
    )

    private fun blockThreadThenRespond(samples: Int) {
        testRule.blockMainThread(samples)
        testRule.services.threadBlockageService?.simulateTargetThreadResponse()
    }

    private fun EmbracePayloadAssertionInterface.deliveredBlockages(): List<Span> =
        getSessionEnvelopes(1).single().data.let { it.spans.orEmpty() + it.spanSnapshots.orEmpty() }
            .filter { it.hasEmbraceAttribute(EmbType.Performance.ThreadBlockage) }
            .sortedBy { it.startTimeNanos }

    private fun EmbracePayloadAssertionInterface.assertBlockageSamples(vararg expected: Int) {
        val spans = deliveredBlockages()
        assertEquals(expected.toList(), spans.map { it.events.orEmpty().size })
        assertEquals(
            expected.map { if (it == 0) "1" else "0" },
            spans.map { it.attributes?.findAttributeValue(EmbAnrAttributes.INTERVAL_CODE) },
        )
    }

    private fun Span.assertResurrected(startMs: Long, endMs: Long, samples: Int) {
        assertEquals("emb-thread-blockage", name)
        assertEquals(startMs, startTimeNanos?.nanosToMillis())
        assertEquals(endMs, endTimeNanos?.nanosToMillis())
        assertEquals(Span.Status.Error, status)
        assertEquals(samples, events?.size)
    }

    private fun nativeCrashIn(deadPart: SessionIdsSnapshot) = NativeCrashData(
        nativeCrashId = "dead-process-crash",
        sessionPartId = deadPart.sessionPartId,
        userSessionId = deadPart.userSessionId,
        timestamp = 0L,
        crash = "crash",
        symbols = null,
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
