package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.listedSequences
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.valuesAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What becomes of a state change made while no session part is in progress, as between two foreground parts of an app
 * whose time in the background is not captured.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateBetweenPartsTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `gap changes appear only as out-of-session counts and opening values of the later part`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("in-first", clock.now())
                }
                test.onStateChange("between-1", clock.now())
                clock.tick()
                test.onStateChange("between-2", clock.now())
                embrace.logInfo("in-the-gap")
                recordSession {
                    test.onStateChange("in-second", clock.now())
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findChangeLog() }

                assertEquals(listOf("in-first"), first.listedValuesOf("test"))
                assertEquals(listOf("in-second"), second.listedValuesOf("test"))
                assertEquals("2", second.attribute("emb.app.state.not_in_session_count.test"))
                assertEquals("between-2", second.valuesAt(0)["test"])

                // a log made in the gap has the current value under a sequence that neither part journals
                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("between-2", log.packedValues()["test"])
                val logSequence = checkNotNull(log.attribute("emb.app.state.seq")).toLong()
                assertTrue(logSequence > first.lastSequence() && logSequence <= second.initialSequence())

                // the numbers of the two parts meet once the changes that no part lists are taken off
                assertEquals(first.lastSequence(), second.initialSequence() - second.changesMadeWithNoPart())
                assertTrue(second.initialSequence() >= first.lastSequence() + 2)
            },
        )
    }

    @Test
    fun `first session part reports pre-session change counts per state`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                test.onStateChange("before-1", clock.now())
                test.onStateChange("before-2", clock.now())
                recordSession()
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()

                // the value the state started with, and the two that followed
                assertEquals("3", changeLog.attribute("emb.app.state.not_in_session_count.test"))
                assertEquals("1", changeLog.attribute("emb.app.state.not_in_session_count.test-wide"))
                assertEquals("before-2", changeLog.valuesAt(0)["test"])
                assertEquals(0L, changeLog.initialSequence() - changeLog.changesMadeWithNoPart())
            },
        )
    }

    @Test
    fun `changes after the final session part are not delivered`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("in-part", clock.now())
                }
                test.onStateChange("after-last-part", clock.now())
            },
            assertAction = {
                // the one part there is was closed before the change, and nothing follows it to carry a count
                val changeLog = getSessionEnvelopes(1).single().findChangeLog()
                assertEquals(listOf("in-part"), changeLog.listedValuesOf("test"))
                assertTrue(checkNotNull(changeLog.attributes).none { it.data == "after-last-part" })
                assertEquals(null, changeLog.attribute("emb.app.state.dropped_count.test"))
            },
        )
    }

    private fun Span.initialSequence(): Long = checkNotNull(attribute("emb.app.state.initial_seq")).toLong()

    /** Sequence of the final in-session change, including rejected ones. */
    private fun Span.lastSequence(): Long =
        initialSequence() + listedSequences().size + (attribute("emb.app.state.dropped_changes")?.toLong() ?: 0L)

    private fun Span.changesMadeWithNoPart(): Long = attributes.orEmpty()
        .filter { it.key.orEmpty().startsWith("emb.app.state.not_in_session_count.") }
        .sumOf { checkNotNull(it.data).toLong() }
}
