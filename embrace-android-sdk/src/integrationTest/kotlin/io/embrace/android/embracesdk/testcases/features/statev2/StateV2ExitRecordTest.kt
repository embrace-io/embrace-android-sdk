package io.embrace.android.embracesdk.testcases.features.statev2

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The record of why the previous process exited carries no state, even when states have values as it is logged.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ExitRecordTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    @Test
    fun `an exit record carries no state in either form`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = {
                setupFakeAeiData(listOf(TestAeiData(ApplicationExitInfo.REASON_ANR, 0, "aei", "timed out").toAeiObject()))
                // the exit record is read on this worker: hold it until the states have values
                getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = true
            },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    repeat(2) { testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).runCurrentlyBlocked() }
                    embrace.logInfo("an ordinary log")
                }
            },
            assertAction = {
                val logs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val exit = logs.single { it.attr("emb.type") == EmbType.System.Exit.value }
                assertTrue(exit.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
                assertTrue(exit.attributes.orEmpty().none { it.key?.startsWith("emb.state.") == true })
                val ordinary = logs.single { it.body == "an ordinary log" }
                assertNotNull(ordinary.attr(StateAttributes.PACKED))
            },
            otelExportAssertion = {
                val exitExported = awaitLogs(1) { it.attributes.toStringMap()["emb.type"] == EmbType.System.Exit.value }.single()
                assertTrue(exitExported.attributes.toStringMap().keys.none { it.startsWith(StateAttributes.STEM) })
                val ordinary = awaitLogs(1) { it.bodyValue?.asString() == "an ordinary log" }.single()
                assertNotNull(ordinary.attributes.toStringMap()[StateAttributes.VALUE_PREFIX + "test"])
            },
        )
    }
}
