package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateDelayedPersistenceTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        appStateSetup(alsoFaked = listOf(Worker.Background.SessionPersistenceWorker))
    }

    @Test
    fun `a change shows at once in logs and spans while its write to disk waits, and its event follows the write`() {
        assumeRecordedState(otelSdkMode)
        val earlyExporter = FakeLogRecordExporter()
        var changeSeq = 0L
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            setupAction = {
                getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            },
            preSdkStartAction = { embrace.addLogRecordExporter(earlyExporter) },
            testCaseAction = {
                val persistence = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    persistence.blockingMode = true
                    source.onStateChange("blocked-change", clock.now())
                    embrace.logInfo("while blocked")
                    val span = checkNotNull(embrace.startSpan("started while blocked"))

                    // the log's stamp does not wait for the write
                    val stamped = returnIfConditionMet(
                        desiredValueSupplier = { earlyExporter.exportedLogs.toList() },
                        dataProvider = { earlyExporter.exportedLogs.toList() },
                        condition = { logs -> logs.any { it.body == "while blocked" } },
                    ).single { it.body == "while blocked" }
                    assertEquals("blocked-change", stamped.attributes[AppStateKeys.VALUE + "test"])

                    // the write is still waiting, so no event shows the change
                    assertEquals(
                        emptyList<String>(),
                        earlyExporter.exportedLogs
                            .filter { it.eventName == AppStateKeys.CHANGE_EVENT }
                            .filter { it.attributes[AppStateKeys.NEW_VALUE] == "blocked-change" }
                            .map { it.eventName },
                    )

                    persistence.runCurrentlyBlocked()
                    persistence.blockingMode = false
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val change = part.changeLog().listedChanges().single { it.name == "test" && it.value == "blocked-change" }
                changeSeq = change.seq

                val log = getDeliveredLogs(1) { it.body == "while blocked" }.single()
                assertEquals("blocked-change", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals(change.seq, checkNotNull(log.attr(AppStateKeys.SEQ)).toLong())
                assertEquals(change.seq.toString(), part.findSpanByName("started while blocked").attr(AppStateKeys.SEQ))
            },
            otelExportAssertion = {
                val events = awaitLogs(1) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "blocked-change"
                }
                assertEquals(changeSeq, events.single().num(AppStateKeys.SEQ))
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
