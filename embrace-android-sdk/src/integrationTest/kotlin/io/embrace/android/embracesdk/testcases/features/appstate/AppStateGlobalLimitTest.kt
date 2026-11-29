package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateGlobalLimitTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `once the combined limit across all states is exceeded, changes are counted but not listed, and the limit is reported`() {
        assumeRecordedState(otelSdkMode)
        // a state declared with a limit of its own above the global one, so that the global one is the one reached
        val bulk = StateDeclaration("bulk", 20_000, emptyList(), null)
        val reported = 10_005
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                eventBus.emit(StateDeclaration.KEY, bulk)
                recordSession {
                    repeat(reported) { i ->
                        eventBus.emit(StateUpdate.KEY, StateUpdate(bulk, "v$i", false, clock.now(), emptyMap(), 0))
                    }
                    embrace.logInfo("after the global limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.listedChanges()
                assertEquals(10_000, listed.size)
                assertEquals("10000", changeLog.attr(AppStateKeys.GLOBAL_CHANGE_LIMIT))
                assertNull(changeLog.attr(AppStateKeys.CHANGE_LIMIT + "bulk"))
                val refused = reported - listed.count { it.name == "bulk" }
                assertTrue(refused >= 5)
                assertEquals(refused.toString(), changeLog.attr(AppStateKeys.DROPPED_COUNT + "bulk"))
                assertEquals("v${reported - 1}", changeLog.attr(AppStateKeys.FINAL_VALUE + "bulk"))

                val log = getDeliveredLogs(1) { it.body == "after the global limit" }.single()
                assertEquals("v${reported - 1}", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["bulk"]?.first)
            },
        )
    }

    @Test
    fun `a value longer than the limit is cut once, before it is listed and stamped, and two that differ past the cut are one`() {
        assumeRecordedState(otelSdkMode)
        val long = "x".repeat(2500)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange(long + "a", clock.now())
                    source.onStateChange(long + "b", clock.now())
                    embrace.logInfo("after the long value")
                }
            },
            assertAction = {
                val cut = "x".repeat(1997) + "..."
                val listed = getSingleSessionEnvelope().changeLog().listedChanges().filter { it.name == "test" }
                assertEquals(listOf(cut), listed.map { it.value })
                val log = getDeliveredLogs(1) { it.body == "after the long value" }.single()
                assertEquals(cut, unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
