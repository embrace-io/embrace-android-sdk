package io.embrace.android.embracesdk.testcases.state

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * The record of why an earlier process exited, which a later process writes.
 */
@Config(shadows = [ShadowActivityManager::class])
@RunWith(RobolectricTestRunner::class)
internal class StateExitRecordTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `app exit info log has no state attributes`() {
        val appLogs = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = {
                setupFakeAeiData(listOf(EXIT.toAeiObject()))
            },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("of-this-process", clock.now())
                    embrace.logInfo("of-this-process")
                }
            },
            assertAction = {
                val logs = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }
                val exit = logs.single { it.attribute("emb.type") == EmbType.System.Exit.value }
                val own = logs.single { it.body == "of-this-process" }

                // neither the stamp nor the attribute for each state that it takes the place of
                assertTrue(checkNotNull(exit.attributes).none { it.key.orEmpty().startsWith("emb.app.state.") })
                assertTrue(checkNotNull(exit.attributes).none { it.key.orEmpty().startsWith("emb.state.") })
                // the foreground/background attribute is unrelated and still present
                assertNotNull(exit.attribute("emb.state"))
                assertEquals("of-this-process", own.packedValues()["test"])

                val exported = appLogs.exportedLogs.toList()
                val exportedExit = exported.single { it.attributes["emb.type"] == EmbType.System.Exit.value }
                assertTrue(exportedExit.attributes.keys.none { it.startsWith("emb.app.state.") })
                val exportedOwn = exported.single { it.body == "of-this-process" }
                assertEquals("of-this-process", exportedOwn.attributes["emb.app.state.value.test"])
            },
        )
    }

    private companion object {
        val EXIT = TestAeiData(ApplicationExitInfo.REASON_ANR, 0, "anr", "trace")
    }
}
