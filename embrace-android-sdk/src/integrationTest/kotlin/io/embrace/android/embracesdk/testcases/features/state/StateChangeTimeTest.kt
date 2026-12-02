package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateChangeTimeTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `a late-reported change keeps its original time but takes the sequence number of when it was recorded`() {
        var happenedAtMs = 0L
        var recordedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val dataSource = findDataSource<TestStateDataSource>()
                    happenedAtMs = clock.now()
                    clock.tick(500)
                    dataSource.onStateChange("learned on time", clock.now())
                    clock.tick(500)
                    recordedAtMs = clock.now()
                    dataSource.onStateChange("learned late", happenedAtMs)
                    embrace.logInfo("after the late change")
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().stateChangeLog().stateChanges("test")
                val onTime = changes.single { it.newValue() == "learned on time" }
                val late = changes.single { it.newValue() == "learned late" }
                assertEquals(happenedAtMs, checkNotNull(late.timestampNanos).nanosToMillis())
                assertTrue(happenedAtMs < recordedAtMs)
                assertTrue(late.seq() > onTime.seq())
                assertTrue(changes.indexOf(late) > changes.indexOf(onTime))

                val log = getSingleLogEnvelope().getLogs { it.body == "after the late change" }.single()
                assertEquals("learned late", log.stampedValues()["test"])
                assertEquals(late.seq(), log.stampedSeq())
            },
        )
    }

    @Test
    fun `a change timestamped before process start or in the future is rejected and counted`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val dataSource = findDataSource<TestStateDataSource>()
                    dataSource.onStateChange("kept", clock.now())
                    dataSource.onStateChange("from the future", clock.now() + 60_000)
                    dataSource.onStateChange("from before the process", 1_000L)
                    embrace.logInfo("after the refused changes")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val values = envelope.stateChangeLog().stateChanges("test").map { it.newValue() }
                assertEquals("kept", values.last())
                assertTrue(values.none { it == "from the future" || it == "from before the process" })

                val log = getSingleLogEnvelope().getLogs { it.body == "after the refused changes" }.single()
                assertEquals("kept", log.stampedValues()["test"])
                assertEquals(2, envelope.findSessionPartSpan().droppedCount(StateDropCount.CHANGE_TIME.telemetryName))
            },
        )
    }
}
