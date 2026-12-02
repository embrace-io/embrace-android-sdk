package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateChangeLimitTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `a state past its own limit lists that many changes and accounts for the rest`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val dataSource = findDataSource<TestStateDataSource>()
                    repeat(OWN_LIMIT + 20) { dataSource.onStateChange("value-$it", clock.now()) }
                    embrace.logInfo("after the own limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                assertEquals((0 until OWN_LIMIT).map { "value-$it" }, changeLog.stateChanges("test").map { it.newValue() })
                assertEquals("$OWN_LIMIT", changeLog.attribute(StateAttributeKeys.CHANGE_LIMIT_PREFIX + "test"))
                assertEquals("20", changeLog.attribute(StateAttributeKeys.DROPPED_COUNT_PREFIX + "test"))
                assertEquals(changeLog.droppedCountTotal(), changeLog.attribute(StateAttributeKeys.DROPPED_CHANGES)?.toInt())
                assertEquals("value-${OWN_LIMIT + 19}", changeLog.attribute(StateAttributeKeys.FINAL_VALUE_PREFIX + "test"))
                assertNull(changeLog.attribute(StateAttributeKeys.TRUNCATED))

                val log = getSingleLogEnvelope().getLogs { it.body == "after the own limit" }.single()
                assertEquals("value-${OWN_LIMIT + 19}", log.stampedValues()["test"])
                assertEquals(changeLog.attribute(StateAttributeKeys.FINAL_SEQ_PREFIX + "test")?.toLong(), log.stampedSeq())
            },
        )
    }

    @Test
    fun `a state declared above the global limit stops being listed at the global limit`() {
        val changes = GLOBAL_LIMIT + 50
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val bulk = eventBus.declareState("bulk", limit = 2 * GLOBAL_LIMIT)
                    repeat(changes) { eventBus.updateState(bulk, "value-$it", clock.now()) }
                    embrace.logInfo("after the global limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                assertEquals(GLOBAL_LIMIT, changeLog.allStateChanges().size)
                assertEquals("$GLOBAL_LIMIT", changeLog.attribute(StateAttributeKeys.GLOBAL_CHANGE_LIMIT))
                assertNull(changeLog.attribute(StateAttributeKeys.CHANGE_LIMIT_PREFIX + "bulk"))

                val listed = changeLog.stateChanges("bulk").size
                assertEquals("${changes - listed}", changeLog.attribute(StateAttributeKeys.DROPPED_COUNT_PREFIX + "bulk"))
                assertEquals(changeLog.droppedCountTotal(), changeLog.attribute(StateAttributeKeys.DROPPED_CHANGES)?.toInt())
                assertEquals("value-${changes - 1}", changeLog.attribute(StateAttributeKeys.FINAL_VALUE_PREFIX + "bulk"))

                val log = getSingleLogEnvelope().getLogs { it.body == "after the global limit" }.single()
                assertEquals("value-${changes - 1}", log.stampedValues()["bulk"])
                assertEquals(changeLog.attribute(StateAttributeKeys.FINAL_SEQ_PREFIX + "bulk")?.toLong(), log.stampedSeq())
            },
        )
    }

    @Test
    fun `drops an instrumentation reports are counted for its state alone, with no final value`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val dataSource = findDataSource<TestStateDataSource>()
                    dataSource.onStateChange("after drops", clock.now(), emptyMap(), 3)
                    dataSource.onStateChange("after drops", clock.now(), emptyMap(), 2)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                assertEquals(listOf("after drops"), changeLog.stateChanges("test").map { it.newValue() })
                assertEquals("5", changeLog.attribute(StateAttributeKeys.DROPPED_COUNT_PREFIX + "test"))
                // drops took no number, so the part's count of numbered changes it does not list leaves them out
                assertNull(changeLog.attribute(StateAttributeKeys.DROPPED_CHANGES))
                assertNull(changeLog.attribute(StateAttributeKeys.FINAL_VALUE_PREFIX + "test"))
                assertNull(changeLog.attribute(StateAttributeKeys.FINAL_SEQ_PREFIX + "test"))
            },
        )
    }

    private companion object {
        const val OWN_LIMIT = 100
        const val GLOBAL_LIMIT = 10_000
    }
}
