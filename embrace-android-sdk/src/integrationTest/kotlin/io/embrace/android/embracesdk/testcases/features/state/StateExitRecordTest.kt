@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.testcases.features.state

import android.app.ApplicationExitInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * App exit info records must not get state attributes under v2.
 */
@Config(shadows = [ShadowActivityManager::class])
@RunWith(AndroidJUnit4::class)
internal class StateExitRecordTest : StateV2TestBase() {

    @Test
    fun `exit info log has no state attributes in either copy`() {
        val exporter = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            setupAction = {
                setupFakeAeiData(listOf(TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "someJvmCrashDetails").toAeiObject()))
            },
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                recordSession { reportTestV2("first") }
            },
            assertAction = {
                getSingleSessionEnvelope().changeLog()
                val exit = getSingleLogEnvelope().getLogOfType(EmbType.System.Exit)
                assertTrue(exit.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
                assertTrue(exit.attributes.orEmpty().none { it.key?.startsWith("emb.state.") == true })
                val exported = exporter.exportedLogs.single { it.attributes["emb.type"] == "sys.exit" }
                assertTrue(exported.attributes.keys.none { it.startsWith("emb.app.state.") || it.startsWith("emb.state.") })
            },
        )
    }
}
