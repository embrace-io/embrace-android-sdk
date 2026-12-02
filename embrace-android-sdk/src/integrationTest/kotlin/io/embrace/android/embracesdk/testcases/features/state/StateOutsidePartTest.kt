package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateOutsidePartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `a change between two parts is listed in neither, but the next part counts it and starts from its value`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession()
                findDataSource<TestStateDataSource>().onStateChange("between parts", clock.now())
                embrace.logInfo("between parts")
                recordSession()
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.stateChangeLog() }
                listOf(first, second).forEach { changeLog ->
                    assertTrue(changeLog.stateChanges("test").none { it.newValue() == "between parts" })
                }
                assertEquals("1", second.attribute(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("between parts", second.initialValues()["test"])

                val log = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }.single { it.body == "between parts" }
                assertEquals("between parts", log.stampedValues()["test"])
                val changeSeq = checkNotNull(log.stampedSeq())
                assertTrue(checkNotNull(second.initialSeq()) >= changeSeq)
                assertTrue(changeSeq > checkNotNull(first.allStateChanges().lastOrNull()?.seq() ?: first.initialSeq()))
            },
        )
    }

    @Test
    fun `a change after a process's final part appears in no change log and no count`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession()
                findDataSource<TestStateDataSource>().onStateChange("after the last part", clock.now())
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                assertTrue(changeLog.stateChanges("test").none { it.newValue() == "after the last part" })
            },
        )
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                assertTrue(changeLog.stateChanges("test").none { it.newValue() == "after the last part" })
                // the one change counted is this process's own first value
                assertEquals("1", changeLog.attribute(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("UNKNOWN", changeLog.initialValues()["test"])
            },
        )
    }
}
