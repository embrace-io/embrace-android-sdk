package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateLimitsTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `a state past its own limit stops being listed, the part says what was refused and logs keep the latest value`() {
        assumeRecordedState(otelSdkMode)
        val reported = 105
        val limit = 100
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    repeat(reported) { i -> source.onStateChange("value$i", clock.now()) }
                    embrace.logInfo("after the limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.listedChanges().filter { it.name == "test" }
                assertEquals((0 until limit).map { "value$it" }, listed.map { it.value })

                // no number is skipped until the state's own limit is reached
                assertEquals((listed.first().seq until listed.first().seq + limit).toList(), listed.map { it.seq })

                assertEquals(limit.toString(), changeLog.attr(AppStateKeys.CHANGE_LIMIT + "test"))
                assertEquals((reported - limit).toString(), changeLog.attr(AppStateKeys.DROPPED_COUNT + "test"))
                assertEquals((reported - limit).toString(), changeLog.attr(AppStateKeys.DROPPED_CHANGES))
                assertEquals("value${reported - 1}", changeLog.attr(AppStateKeys.FINAL_VALUE + "test"))
                assertNull(changeLog.attr(AppStateKeys.TRUNCATED))

                val finalSeq = checkNotNull(changeLog.attr(AppStateKeys.FINAL_SEQ + "test")).toLong()
                assertEquals(listed.last().seq + (reported - limit), finalSeq)

                val log = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "after the limit" }
                assertEquals("value${reported - 1}", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals(finalSeq, checkNotNull(log.attr(AppStateKeys.SEQ)).toLong())
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
