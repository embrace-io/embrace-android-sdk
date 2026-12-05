package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.REFUSED_TEXT
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Hosted SDK reports into native-defined states via the internal interface's reportState.
 */
@RunWith(AndroidJUnit4::class)
internal class StateHostedReportTest : StateV2TestBase() {

    @Test
    fun `hosted SDK report is recorded at its timestamp and stamped on the next log`() {
        var reportedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    clock.tick(1000)
                    reportedAtMs = clock.now() - 100
                    hosted().reportState(NAME, "from-the-host", reportedAtMs)
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().changeLog().changesOf(NAME).single()
                assertEquals("from-the-host", change.attribute(NEW_VALUE))
                assertEquals(reportedAtMs * NANOS_PER_MS, change.timestampNanos)
                assertEquals("from-the-host", allLogs().single { it.body == "after" }.packedValues()[NAME])
            },
        )
    }

    @Test
    fun `rejected hosted reports leave state untouched`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    hosted().reportState("undeclared", "x", clock.now())
                    hosted().reportState("test", "x", clock.now())
                    hosted().reportState(NAME, "", clock.now())
                    hosted().reportState(NAME, REFUSED_TEXT, clock.now())
                    hosted().reportState(null, "x", clock.now())
                    hosted().reportState(NAME, null, clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals(emptyList<Any>(), changeLog.changesOf(NAME) + changeLog.changesOf("test") + changeLog.changesOf("undeclared"))
                val stamp = allLogs().single { it.body == "after" }.packedValues()
                assertEquals("unknown", stamp[NAME])
                assertEquals("UNKNOWN", stamp["test"])
                assertEquals(null, stamp["undeclared"])
            },
        )
    }

    @Test
    fun `last writer wins across native and hosted reports`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    hosted().reportState(NAME, "host-1", clock.now())
                    clock.tick()
                    reportTestV2("native")
                    clock.tick()
                    hosted().reportState(NAME, "host-2", clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().changeLog().changesOf(NAME)
                assertEquals(listOf("host-1", "native", "host-2"), changes.map { it.attribute(NEW_VALUE) })
                assertEquals("host-2", allLogs().single { it.body == "after" }.packedValues()[NAME])
            },
        )
    }

    @Test
    fun `screen names containing ids are not normalized`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    hosted().reportState(SCREEN, "product/12345", clock.now())
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().changeLog().changesOf(SCREEN)
                assertEquals(1, changes.count { it.attribute(NEW_VALUE) == "product/12345" })
            },
        )
    }

    private fun hosted() = EmbraceInternalApi.reactNativeInternalInterface

    private fun EmbracePayloadAssertionInterface.allLogs(): List<Log> = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }

    private companion object {
        const val NEW_VALUE = "emb.app.state.new_value"
        const val SCREEN = "screen-automatic"
        const val NANOS_PER_MS = 1_000_000L
    }
}
