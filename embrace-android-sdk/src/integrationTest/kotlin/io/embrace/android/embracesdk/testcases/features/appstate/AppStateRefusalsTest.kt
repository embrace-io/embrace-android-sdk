package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * What the SDK refuses, leaves out or counts as state is reported, seen in what the whole SDK delivers.
 *
 * Journal writes run inline, and the worker that hands state events to an app's exporters runs only when a test lets it.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateRefusalsTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        appStateSetup(alsoFaked = listOf(Worker.Background.SessionPersistenceWorker, Worker.Background.StateReplayWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
        }
    }

    @Test
    fun `reporting to a data source that was never enabled changes nothing and adds to the undeclared-update count`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val notStarted = TestStateDataSource(findDataSource<TestStateDataSource>().instrumentationArgs())
                recordSession {
                    notStarted.onStateChange("too-early", clock.now())
                    embrace.logInfo("after the early report")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals(emptyList<String>(), part.data.spans.orEmpty().map { it.name }.filter { it == "emb-state-test" })
                assertTrue(part.changeLog().listedChanges().none { it.value == "too-early" })
                val log = getDeliveredLogs(1) { it.body == "after the early report" }.single()
                assertEquals(emptyList<String>(), log.attributes.keys().filter { it.startsWith(AppStateKeys.V1_STEM) })
                assertEquals("UNKNOWN", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals(1, part.sdkCount("state_undeclared_update"))
            },
        )
    }

    @Test
    fun `unconvertible hosted text is dropped under its own counter, which wins over a bad timestamp on the same report`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = HostedTestDataSource(findDataSource<TestStateDataSource>().instrumentationArgs(), converts = false)
                source.onDataCaptureEnabled()
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    hosted.reportState(HOSTED_STATE, "unconvertible", clock.now())
                    // bad in both text and time: only the text is counted
                    hosted.reportState(HOSTED_STATE, "unconvertible-and-late", clock.now() + 60_000)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.changeLog().listedChanges().none { it.value.startsWith("unconvertible") })
                assertEquals(2, part.sdkCount("state_hosted_value"))
                assertEquals(0, part.sdkCount("state_undeclared_update"))
                assertEquals(0, part.sdkCount("state_change_time"))
            },
        )
    }

    @Test
    fun `starting a data source's capture again keeps its first declaration, so later hosted and own reports are recorded`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = HostedTestDataSource(findDataSource<TestStateDataSource>().instrumentationArgs(), converts = true)
                source.onDataCaptureEnabled()
                source.onDataCaptureEnabled()
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState(HOSTED_STATE, "hosted-after-restart", clock.now())
                    source.onStateChange("own-after-restart", clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val listed = part.changeLog().listedChanges().filter { it.name == HOSTED_STATE }.map { it.value }
                assertEquals(listOf("hosted-after-restart", "own-after-restart"), listed)
                assertEquals(0, part.sdkCount("state_undeclared_update"))
                assertEquals(0, part.sdkCount("state_declaration"))
            },
        )
    }

    @Test
    fun `an oversized opening record leaves the part without an emb-states span and adds to the stopped-journal count`() {
        assumeRecordedState(otelSdkMode)
        // 600 states of about 2,000 characters each make the opening record exceed the per-record size cap
        val states = (0 until 600).map { StateDeclaration("wide-$it", 100, emptyList(), null) }
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                states.forEach { declaration ->
                    eventBus.emit(StateDeclaration.KEY, declaration)
                    val value = "v".repeat(1_990) + declaration.name
                    eventBus.emit(StateUpdate.KEY, StateUpdate(declaration, value, false, clock.now(), emptyMap(), 0))
                }
                recordSession { embrace.logInfo("logged while the journal is absent") }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLogOrNull())
                assertTrue(part.sdkCount("state_journal_stopped") >= 1)
                assertEquals(0, part.sdkCount("state_journal_unread"))
                val log = getDeliveredLogs(1) { it.body == "logged while the journal is absent" }.single()
                assertEquals(states.size, unpack(checkNotNull(log.attr(AppStateKeys.PACKED))).keys.count { it.startsWith("wide-") })
            },
        )
    }

    @Test
    fun `hosted reports with timestamps before process start or in the future are refused and counted as bad times`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = HostedTestDataSource(findDataSource<TestStateDataSource>().instrumentationArgs(), converts = true)
                source.onDataCaptureEnabled()
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    hosted.reportState(HOSTED_STATE, "from-the-future", clock.now() + 60_000)
                    hosted.reportState(HOSTED_STATE, "from-the-past", 1)
                    hosted.reportState(HOSTED_STATE, "in-range", clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val listed = part.changeLog().listedChanges().filter { it.name == HOSTED_STATE }.map { it.value }
                assertEquals(listOf("in-range"), listed)
                assertEquals(2, part.sdkCount("state_change_time"))
                assertEquals(0, part.sdkCount("state_undeclared_update"))
            },
        )
    }

    @Test
    fun `changes an instrumentation says it missed are in the state's dropped count and take no number`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("first", clock.now())
                    source.onStateChange("second", clock.now(), droppedTransitions = 3)
                    source.onStateChange("second", clock.now(), droppedTransitions = 2)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals("5", changeLog.attr(AppStateKeys.DROPPED_COUNT + "test"))
                assertNull(changeLog.attr(AppStateKeys.DROPPED_CHANGES))
                val listed = changeLog.listedChanges()
                assertEquals(listOf("first", "second"), listed.filter { it.name == "test" }.map { it.value })
                val seqs = listed.map { it.seq }
                assertEquals((seqs.first() until seqs.first() + seqs.size).toList(), seqs)
            },
        )
    }

    @Test
    fun `once the replay queue holds a thousand entries, later change events are skipped and counted, yet the change log lists every change`() {
        assumeRecordedState(otelSdkMode)
        val bulk = StateDeclaration("bulk", 20_000, emptyList(), null)
        val changes = 1_010
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                eventBus.emit(StateDeclaration.KEY, bulk)
                val replay = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker)
                recordSession {
                    // what waits before the changes, such as the part's snapshot, goes first, so the changes alone wait
                    replay.runCurrentlyBlocked()
                    repeat(changes) { i ->
                        eventBus.emit(StateUpdate.KEY, StateUpdate(bulk, "v$i", false, clock.now(), emptyMap(), 0))
                    }
                }
                replay.runCurrentlyBlocked()
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals(changes, part.changeLog().listedChanges().count { it.name == "bulk" })
                val leftOut = part.sdkCount("state_change_event")
                // a change of another state made later in the part finds the queue full as well
                assertTrue("left out: $leftOut", leftOut >= changes - 1_000)
            },
            otelExportAssertion = {
                val events = awaitLogs(1_000) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NAME) == "bulk"
                }
                assertEquals((0 until 1_000).map { "v$it" }, events.map { it.str(AppStateKeys.NEW_VALUE) })
            },
        )
    }

    /**
     * A state that takes reports from a hosted SDK, and turns them into values only if it [converts].
     */
    private class HostedTestDataSource(args: InstrumentationArgs, private val converts: Boolean) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::HostedTestState,
        defaultValue = "unset",
    ) {
        override val takesHostedReports: Boolean = true

        override fun hostedValue(value: String): Any? = value.takeIf { converts }
    }

    private class HostedTestState(initialValue: Any) : SchemaType.State<Any>(initialValue, HOSTED_STATE)

    internal companion object {
        private const val HOSTED_STATE = "hosted-test"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
