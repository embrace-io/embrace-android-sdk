package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.listedSequences
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedGeneratedNames
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.valuesAt
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What Embrace is sent of a session part's state changes: one span that lists them, last in the part's payload.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateChangeLogTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `session payload ends with a single state span holding initial values and change events`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    clock.tick()
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    clock.tick()
                    findDataSource<TestStateDataSource>().onStateChange("c", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = checkNotNull(envelope.data.spans).last()
                assertEquals("emb-states", changeLog.name)
                // no per-state spans
                assertEquals(listOf("emb-states"), envelope.findSpansOfType(EmbType.State).map { it.name })

                val opened = changeLog.valuesAt(0)
                assertEquals(setOf("network", "power", "screen-automatic", "test", "lazy-init", "test-wide"), opened.keys)
                assertEquals("UNKNOWN", opened["test"])
                assertEquals("start", opened["test-wide"])

                assertEquals(listOf("a", "c"), changeLog.listedValuesOf("test"))
                assertEquals(listOf("b"), changeLog.listedValuesOf("test-wide"))
                val initialSequence = checkNotNull(changeLog.attribute("emb.app.state.initial_seq")).toLong()
                val sequences = changeLog.listedSequences()
                assertEquals(sequences.sorted().distinct(), sequences)
                assertEquals(initialSequence + 1, sequences.first())
                assertEquals(Span.Status.UNSET, changeLog.status)
                assertNull(changeLog.attribute("emb.app.state.truncated"))
            },
        )
    }

    @Test
    fun `state span ids are derived from the session part id and its bounds match the session span`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val session = envelope.findSessionPartSpan()
                val changeLog = envelope.findChangeLog()
                val partId = checkNotNull(session.attribute("emb.session_part_id"))

                val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val hex = digest.joinToString("") { "%02x".format(it) }
                assertEquals(hex.substring(0, 32), changeLog.traceId)
                assertEquals(hex.substring(32, 48), changeLog.spanId)
                assertEquals("0000000000000000", changeLog.parentSpanId)
                assertNull(changeLog.links)

                assertEquals(session.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(session.endTimeNanos, changeLog.endTimeNanos)
                assertEquals("state", changeLog.attribute("emb.type"))
                assertEquals("true", changeLog.attribute("emb.private"))
                listOf("emb.process_identifier", "emb.session_part_id", "emb.user_session_id").forEach { key ->
                    assertEquals(checkNotNull(session.attribute(key)), changeLog.attribute(key))
                }
            },
        )
    }

    @Test
    fun `log stamp equals the state span replayed to the log sequence number`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("after-a")
                    clock.tick()
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    findDataSource<TestStateDataSource>().onStateChange("c", clock.now())
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                val log = getSingleLogEnvelope().getLastLog()

                val sequence = checkNotNull(log.attribute("emb.app.state.seq")).toLong()
                assertEquals(changeLog.valuesAt(sequence), log.packedValues())
                assertEquals("a", log.packedValues()["test"])
                assertEquals("start", log.packedValues()["test-wide"])
                // the stamp takes the place of an attribute for each state
                assertTrue(checkNotNull(log.attributes).none { it.key.orEmpty().startsWith("emb.state.") })
                assertFalse(checkNotNull(log.attributes).any { it.key.orEmpty().startsWith("emb.app.state.value") })
            },
        )
    }

    @Test
    fun `per-state limit overflow is summarized with drop counts and final value`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    repeat(TEST_STATE_LIMIT + REFUSED) { test.onStateChange("v${it + 1}", clock.now()) }
                    embrace.logInfo("past-the-limit")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val log = getSingleLogEnvelope().getLastLog()

                assertEquals((1..TEST_STATE_LIMIT).map { "v$it" }, changeLog.listedValuesOf("test"))
                assertEquals(TEST_STATE_LIMIT.toString(), changeLog.attribute("emb.app.state.change_limit.test"))
                assertEquals(REFUSED.toString(), changeLog.attribute("emb.app.state.dropped_count.test"))
                assertEquals(REFUSED.toString(), changeLog.attribute("emb.app.state.dropped_changes"))
                assertEquals("v${TEST_STATE_LIMIT + REFUSED}", changeLog.attribute("emb.app.state.final_value.test"))
                assertNull(changeLog.attribute("emb.app.state.global_change_limit"))
                assertNull(changeLog.attribute("emb.app.state.truncated"))
                // no other state lost anything, so nothing is said of them
                assertNull(changeLog.attribute("emb.app.state.dropped_count.test-wide"))
                assertNull(changeLog.attribute("emb.app.state.final_value.test-wide"))

                // a log made past the limit still has the state's true value, under a number the span does not list
                assertEquals("v${TEST_STATE_LIMIT + REFUSED}", log.packedValues()["test"])
                assertEquals(changeLog.attribute("emb.app.state.final_seq.test"), log.attribute("emb.app.state.seq"))
                val lastListed = checkNotNull(changeLog.events).last { it.name == "emb-state-test" }.attribute("emb.app.state.seq")
                assertEquals(
                    checkNotNull(lastListed).toLong() + REFUSED,
                    checkNotNull(log.attribute("emb.app.state.seq")).toLong(),
                )

                // the SDK's own telemetry counts each change the limit refused
                assertEquals(
                    REFUSED.toString(),
                    envelope.findSessionPartSpan().attribute("emb.private.applied_limit.state_change_limit.drop"),
                )
            },
        )
    }

    @Test
    fun `global limit overflow is flagged and affects all states`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    repeat(GLOBAL_LIMIT + REFUSED) { wide.onStateChange("v${it + 1}", clock.now()) }
                    findDataSource<TestStateDataSource>().onStateChange("after", clock.now())
                    embrace.logInfo("past-the-limit")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val log = getSingleLogEnvelope().getLastLog()

                assertEquals(GLOBAL_LIMIT, checkNotNull(changeLog.events).size)
                assertEquals(GLOBAL_LIMIT.toString(), changeLog.attribute("emb.app.state.global_change_limit"))
                // the state's own limit is above the one that stopped it
                assertNull(changeLog.attribute("emb.app.state.change_limit.test-wide"))
                assertTrue(changeLog.listedValuesOf("test").none { it == "after" })
                assertEquals("after", changeLog.attribute("emb.app.state.final_value.test"))
                assertEquals("1", changeLog.attribute("emb.app.state.dropped_count.test"))
                val listedOfWide = changeLog.listedValuesOf("test-wide").size
                assertEquals(
                    (GLOBAL_LIMIT + REFUSED - listedOfWide).toString(),
                    changeLog.attribute("emb.app.state.dropped_count.test-wide"),
                )
                assertEquals("v${GLOBAL_LIMIT + REFUSED}", log.packedValues()["test-wide"])
                assertEquals("after", log.packedValues()["test"])
                assertEquals(
                    changeLog.attribute("emb.app.state.dropped_changes"),
                    envelope.findSessionPartSpan().attribute("emb.private.applied_limit.state_global_change_limit.drop"),
                )
            },
        )
    }

    @Test
    fun `drops reported by instrumentation increase the per-state drop count`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("a", clock.now(), droppedTransitions = 3)
                    // the same value again still delivers what was missed
                    test.onStateChange("a", clock.now(), droppedTransitions = 2)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertEquals(listOf("a"), changeLog.listedValuesOf("test"))
                assertEquals("5", changeLog.attribute("emb.app.state.dropped_count.test"))
                assertNull(changeLog.attribute("emb.app.state.change_limit.test"))
            },
        )
    }

    @Test
    fun `change events keep declared attribute keys only`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("a", clock.now())
                    test.leavingAttributes = mapOf(TestStateDataSource.ATTRIBUTE_TWO to "2")
                    test.onStateChange(
                        "b",
                        clock.now(),
                        mapOf(
                            TestStateDataSource.ATTRIBUTE_ONE to "1",
                            "undeclared" to "x",
                            "emb.app.state.new_value" to "spoofed",
                            "emb.state.test" to "spoofed",
                        ),
                    )
                }
            },
            assertAction = {
                val event = checkNotNull(getSingleSessionEnvelope().findChangeLog().events).last { it.name == "emb-state-test" }
                assertEquals(
                    setOf("emb.app.state.seq", "emb.app.state.new_value", TestStateDataSource.ATTRIBUTE_ONE, TestStateDataSource.ATTRIBUTE_TWO),
                    checkNotNull(event.attributes).map { it.key }.toSet(),
                )
                assertEquals("b", event.attribute("emb.app.state.new_value"))
                assertEquals("1", event.attribute(TestStateDataSource.ATTRIBUTE_ONE))
                assertEquals("2", event.attribute(TestStateDataSource.ATTRIBUTE_TWO))
            },
        )
    }

    @Test
    fun `change events are capped at seven declared attribute keys`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    wide.onStateChange("b", clock.now(), WideLimitStateDataSource.ATTRIBUTE_KEYS.associateWith { "x" })
                }
            },
            assertAction = {
                val event = checkNotNull(getSingleSessionEnvelope().findChangeLog().events).last { it.name == "emb-state-test-wide" }
                val own = checkNotNull(event.attributes).map { it.key.orEmpty() }.filterNot { it.startsWith("emb.app.state.") }
                assertEquals(WideLimitStateDataSource.ATTRIBUTE_KEYS.take(MAX_ATTRIBUTE_KEYS), own)
            },
        )
    }

    @Test
    fun `background part opened at startup records initial values as events and flags generated ones`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = stateRecorderRemoteConfig(backgroundActivity = true),
            testCaseAction = {
                embrace.logInfo("before-any-screen")
                recordSession()
            },
            assertAction = {
                val background = getSessionEnvelopes(1, state = ProcessState.BACKGROUND).first()
                val changeLog = background.findChangeLog()
                val log = getSingleLogEnvelope().getLastLog()

                assertEquals("0", changeLog.attribute("emb.app.state.initial_seq"))
                assertTrue(checkNotNull(changeLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.initial_value") })
                assertEquals(1L, changeLog.listedSequences().first())
                assertNull(background.findSessionPartSpan().attribute("emb.app.state.seq"))

                val screen = checkNotNull(changeLog.events).first { it.name == "emb-state-screen-automatic" }
                assertEquals("Initializing", screen.attribute("emb.app.state.new_value"))
                assertEquals("system", screen.attribute("emb.app.state.new_value_type"))
                val network = checkNotNull(changeLog.events).first { it.name == "emb-state-network" }
                assertNull(network.attribute("emb.app.state.new_value_type"))
                assertEquals("unknown", changeLog.listedValuesOf("power").first())

                // all states are populated at startup, and only placeholders are flagged as generated
                assertEquals(
                    setOf("network", "power", "screen-automatic", "test", "lazy-init", "test-wide"),
                    log.packedValues().keys,
                )
                assertEquals(setOf("screen-automatic"), log.packedGeneratedNames())
                assertTrue(checkNotNull(log.attribute("emb.app.state.packed")).contains("screen-automatic~Initializing"))
                assertEquals(changeLog.valuesAt(checkNotNull(log.attribute("emb.app.state.seq")).toLong()), log.packedValues())
            },
        )
    }

    @Test
    fun `overlong values are truncated consistently in events and stamps`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    test.onStateChange("x".repeat(MAX_VALUE_LENGTH + 500), clock.now())
                    // the same once cut, so not a change
                    test.onStateChange("x".repeat(MAX_VALUE_LENGTH + 900), clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val cut = "x".repeat(MAX_VALUE_LENGTH - 3) + "..."
                assertEquals(listOf(cut), getSingleSessionEnvelope().findChangeLog().listedValuesOf("test"))
                assertEquals(cut, getSingleLogEnvelope().getLastLog().packedValues()["test"])
            },
        )
    }

    @Test
    fun `events keep reporter timestamps while sequence numbers follow arrival order`() {
        var earlier = 0L
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    earlier = clock.now()
                    clock.tick(500)
                    findDataSource<TestStateDataSource>().onStateChange("now", clock.now())
                    findDataSource<TestStateDataSource>().onStateChange("earlier", earlier)
                    // a time the SDK's clock has not reached, and one from before the process began
                    findDataSource<TestStateDataSource>().onStateChange("too-late", clock.now() + 1)
                    findDataSource<TestStateDataSource>().onStateChange("too-early", 1L)
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertEquals(listOf("now", "earlier"), changeLog.listedValuesOf("test"))
                val events = checkNotNull(changeLog.events).filter { it.name == "emb-state-test" }
                assertEquals(earlier.millisToNanos(), events[1].timestampNanos)
                assertTrue(checkNotNull(events[0].timestampNanos) > checkNotNull(events[1].timestampNanos))
                assertEquals(
                    checkNotNull(events[0].attribute("emb.app.state.seq")).toLong() + 1,
                    checkNotNull(events[1].attribute("emb.app.state.seq")).toLong(),
                )
                // a report refused for its time leaves the state as it was
                assertEquals("earlier", getSingleLogEnvelope().getLastLog().packedValues()["test"])
            },
        )
    }

    private companion object {
        const val TEST_STATE_LIMIT = 100
        const val GLOBAL_LIMIT = 10_000
        const val REFUSED = 5
        const val MAX_VALUE_LENGTH = 2_000
        const val MAX_ATTRIBUTE_KEYS = 7
    }
}
