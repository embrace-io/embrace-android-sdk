package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.valuesAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * How a span says which state held when it started and when it ended.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateSpanLinkTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `span start and end sequence numbers bracket an intervening change`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("first", clock.now())
                    val span = checkNotNull(embrace.startSpan("between"))
                    embrace.logInfo("between")
                    clock.tick()
                    findDataSource<WideLimitStateDataSource>().onStateChange("second", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val span = envelope.findSpanByName("between")
                val events = checkNotNull(changeLog.events)
                val first = events.single { it.name == "emb-state-test" }.attribute("emb.app.state.seq")
                val second = events.single { it.name == "emb-state-test-wide" }.attribute("emb.app.state.seq")

                assertNotEquals(first, second)
                assertEquals(first, span.attribute("emb.app.state.seq"))
                assertEquals(second, span.attribute("emb.app.state.end_seq"))
                assertEquals(first, getSingleLogEnvelope().getLastLog().attribute("emb.app.state.seq"))

                // the same payload resolves both numbers to values
                assertEquals("first", changeLog.valuesAt(checkNotNull(first).toLong())["test"])
                assertEquals("start", changeLog.valuesAt(checkNotNull(first).toLong())["test-wide"])
                assertEquals("second", changeLog.valuesAt(checkNotNull(second).toLong())["test-wide"])
            },
        )
    }

    @Test
    fun `unchanged state leaves a span without an end sequence number`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("first", clock.now())
                    clock.tick()
                    checkNotNull(embrace.startSpan("quiet")).stop()
                }
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findSpanByName("quiet")
                assertTrue(checkNotNull(span.attribute("emb.app.state.seq")).toLong() > 0)
                assertNull(span.attribute("emb.app.state.end_seq"))
                // no value attributes on the span
                assertTrue(checkNotNull(span.attributes).none { it.key.orEmpty().startsWith("emb.app.state.value") })
            },
        )
    }

    @Test
    fun `completed span recording resolves sequence numbers from the snapshot window`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("one", clock.now())
                    clock.tick(10)
                    val startedAt = clock.now()
                    clock.tick(10)
                    test.onStateChange("two", clock.now())
                    clock.tick(10)
                    val endedAt = clock.now()
                    clock.tick(10)
                    test.onStateChange("three", clock.now())
                    embrace.recordCompletedSpan("recorded-late", startedAt, endedAt)
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val span = envelope.findSpanByName("recorded-late")
                val numbers = checkNotNull(changeLog.events).filter { it.name == "emb-state-test" }.map { it.attribute("emb.app.state.seq") }

                assertEquals(numbers[0], span.attribute("emb.app.state.seq"))
                assertEquals(numbers[1], span.attribute("emb.app.state.end_seq"))
            },
        )
    }

    @Test
    fun `completed span that started before the snapshot window reaches carries neither sequence number`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    wide.onStateChange("before", clock.now())
                    clock.tick(10)
                    val startedAt = clock.now()
                    clock.tick(10)
                    repeat(CHANGES_PAST_WINDOW) {
                        wide.onStateChange("v$it", clock.now())
                        clock.tick(1)
                    }
                    embrace.recordCompletedSpan("started-too-long-ago", startedAt, clock.now())
                }
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findSpanByName("started-too-long-ago")
                assertNull(span.attribute("emb.app.state.seq"))
                // states changed while it ran, and still it gets no end number: its start could not be placed
                assertNull(span.attribute("emb.app.state.end_seq"))
            },
        )
    }

    @Test
    fun `custom span attributes with the reserved state prefix are rejected`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("first", clock.now())
                    val span = checkNotNull(embrace.startSpan("written-to"))
                    // refused the way any attribute the span does not take is refused
                    assertFalse(span.addAttribute("emb.app.state.seq", "spoofed"))
                    assertFalse(span.addAttribute("emb.app.state.custom", "spoofed"))
                    assertTrue(span.addAttribute("emb.state.custom", "kept"))
                    span.stop()
                }
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findSpanByName("written-to")
                assertTrue(checkNotNull(span.attribute("emb.app.state.seq")).toLong() > 0)
                assertNull(span.attribute("emb.app.state.custom"))
                assertEquals("kept", span.attribute("emb.state.custom"))
            },
        )
    }

    private companion object {
        // more changes than the recorder keeps snapshots of
        const val CHANGES_PAST_WINDOW = 70
    }
}
