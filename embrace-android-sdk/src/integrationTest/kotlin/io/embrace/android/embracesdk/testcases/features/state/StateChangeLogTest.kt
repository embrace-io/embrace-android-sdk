package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.declaration.StateChannels
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * End-to-end v2 payload checks: the `emb-states` span plus state attributes on logs and spans.
 */
@RunWith(AndroidJUnit4::class)
internal class StateChangeLogTest : StateV2TestBase() {

    @Test
    fun `a change shows up in later logs, spans and the next part's opening`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    clock.tick(10)
                    embrace.logInfo("after")
                    embrace.startSpan("after").stop()
                }
                recordSession()
            },
            assertAction = {
                val (part, nextPart) = getSessionEnvelopes(2)
                val changeSeq = checkNotNull(part.changeLog().changesOf(NAME).single().longAttribute(SEQ))
                val log = allLogs().single { it.body == "after" }
                assertEquals("first", log.packedValues()[NAME])
                assertEquals(changeSeq, log.seq())
                assertEquals(changeSeq, part.spanNamed("after").longAttribute(SEQ))
                assertEquals("first", nextPart.changeLog().attribute("emb.app.state.initial_value.$NAME"))
            },
        )
    }

    @Test
    fun `backdated change keeps its timestamp and recording order while out of range timestamps are rejected`() {
        var onTimeMs = 0L
        var lateMs = 0L
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    clock.tick(5000)
                    onTimeMs = clock.now()
                    reportTestV2("on-time")
                    clock.tick(1000)
                    lateMs = clock.now() - 2000
                    testV2State().onStateChange("late", lateMs)
                    testV2State().onStateChange("before-the-process", clock.now() - ONE_HOUR_MS)
                    testV2State().onStateChange("in-the-future", clock.now() + 1)
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().changeLog().changesOf(NAME)
                assertEquals(listOf("on-time", "late"), changes.map { it.attribute(NEW_VALUE) })
                assertEquals(listOf(onTimeMs, lateMs), changes.map { checkNotNull(it.timestampNanos) / NANOS_PER_MS })
                val (onTimeSeq, lateSeq) = changes.map { checkNotNull(it.longAttribute(SEQ)) }
                assertTrue(lateSeq > onTimeSeq)
                assertEquals("late", allLogs().single { it.body == "after" }.packedValues()[NAME])
            },
        )
    }

    @Test
    fun `per-state cap truncates the event list and records drop counts and the final value`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    repeat(LIMIT + 5) { i ->
                        findDataSource<TestStateDataSource>().onStateChange("value-$i", clock.tick())
                    }
                    embrace.logInfo("after the limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.changesOf("test")
                assertEquals((0 until LIMIT).map { "value-$it" }, listed.map { it.attribute(NEW_VALUE) })
                assertEquals("$LIMIT", changeLog.attribute("emb.app.state.change_limit.test"))
                assertEquals("5", changeLog.attribute("emb.app.state.dropped_count.test"))
                assertEquals("5", changeLog.attribute("emb.app.state.dropped_changes"))
                assertEquals("value-${LIMIT + 4}", changeLog.attribute("emb.app.state.final_value.test"))
                val log = allLogs().single { it.body == "after the limit" }
                assertEquals("value-${LIMIT + 4}", log.packedValues()["test"])
                assertEquals(changeLog.longAttribute("emb.app.state.final_seq.test"), log.seq())
                assertEquals(checkNotNull(listed.last().longAttribute(SEQ)) + 5, log.seq())
                assertNull(changeLog.attribute("emb.app.state.truncated"))
                assertNull(changeLog.attribute("emb.app.state.global_change_limit"))
            },
        )
    }

    @Test
    fun `global cap applies to a test state whose own cap is higher`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    repeat(GLOBAL_LIMIT + 3) { i -> reportTestV2("value-$i") }
                    embrace.logInfo("after the limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listedChanges = changeLog.events.orEmpty().filter { it.name?.startsWith("emb-state-") == true }
                assertEquals(GLOBAL_LIMIT, listedChanges.size)
                assertEquals("$GLOBAL_LIMIT", changeLog.attribute("emb.app.state.global_change_limit"))
                assertNull(changeLog.attribute("emb.app.state.change_limit.$NAME"))
                val refused = GLOBAL_LIMIT + 3 - changeLog.changesOf(NAME).size
                assertEquals("$refused", changeLog.attribute("emb.app.state.dropped_count.$NAME"))
                // the screen's change as the part ends is refused too
                assertEquals("${refused + 1}", changeLog.attribute("emb.app.state.dropped_changes"))
                assertEquals("1", changeLog.attribute("emb.app.state.dropped_count.$SCREEN"))
                assertEquals("value-${GLOBAL_LIMIT + 2}", changeLog.attribute("emb.app.state.final_value.$NAME"))
                assertEquals("value-${GLOBAL_LIMIT + 2}", allLogs().single { it.body == "after the limit" }.packedValues()[NAME])
            },
        )
    }

    @Test
    fun `instrumentation-reported drops add to the dropped count`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("first", droppedChanges = 2)
                    clock.tick()
                    reportTestV2("first", droppedChanges = 3)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals(listOf("first"), changeLog.changesOf(NAME).map { it.attribute(NEW_VALUE) })
                assertEquals("5", changeLog.attribute("emb.app.state.dropped_count.$NAME"))
                assertNull(changeLog.attribute("emb.app.state.dropped_changes"))
                assertNull(changeLog.attribute("emb.app.state.change_limit.$NAME"))
            },
        )
    }

    @Test
    fun `values exist from data source start and generated values are flagged`() {
        testRule.runTest(
            instrumentedConfig = NETWORK_CAPTURED,
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                embrace.logInfo("before any part")
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                    embrace.logInfo("in the part")
                }
                embrace.logInfo("in the background")
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val logs = allLogs()
                val states = setOf(NAME, "test", "network", "power", SCREEN)
                logs.forEach { log -> assertEquals(log.body, states, log.packedValues().keys.intersect(states)) }

                val first = logs.single { it.body == "before any part" }.packedValues()
                assertEquals("unknown", first[NAME])
                assertEquals("unverified", first["network"])
                assertEquals("unknown", changeLog.initialValues()[NAME])
                assertEquals("1", changeLog.attribute("emb.app.state.not_in_session_count.$NAME"))

                val inPart = logs.single { it.body == "in the part" }
                assertEquals("wifi", inPart.packedValues()["network"])
                assertTrue(SCREEN !in inPart.generatedInPacked())
                assertTrue("network" !in inPart.generatedInPacked())
                val background = logs.single { it.body == "in the background" }
                assertEquals("Backgrounded", background.packedValues()[SCREEN])
                assertTrue(SCREEN in background.generatedInPacked())
                assertTrue("network" !in background.generatedInPacked())

                val backgrounded = changeLog.changesOf(SCREEN).last()
                assertEquals("Backgrounded", backgrounded.attribute(NEW_VALUE))
                assertEquals("system", backgrounded.attribute("emb.app.state.new_value_type"))
                assertNull(changeLog.changesOf("network").single().attribute("emb.app.state.new_value_type"))
            },
        )
    }

    @Test
    fun `change events keep declared keys only and their new value cannot be overridden`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2(
                        "second",
                        attributes = mapOf(
                            "test.reason" to "why",
                            "undeclared" to "x",
                            "emb.app.state.new_value" to "not the value",
                            "emb.state.test-v2" to "not the value",
                        ),
                    )
                }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().changeLog().changesOf(NAME).single()
                assertEquals(setOf(SEQ, NEW_VALUE, "test.reason"), change.attributes.orEmpty().map { it.key }.toSet())
                assertEquals("second", change.attribute(NEW_VALUE))
                assertEquals("why", change.attribute("test.reason"))
            },
        )
    }

    @Test
    fun `changes between parts are tallied on the next part without events`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("in-first")
                }
                reportTestV2("between-1")
                clock.tick()
                reportTestV2("between-2")
                recordSession {
                    reportTestV2("in-second")
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.changeLog() }
                val listedValues = (first.changesOf(NAME) + second.changesOf(NAME)).map { it.attribute(NEW_VALUE) }
                assertEquals(listOf("in-first", "in-second"), listedValues)

                assertEquals("2", second.attribute("emb.app.state.not_in_session_count.$NAME"))
                assertEquals("between-2", second.initialValues()[NAME])
                val initialSeq = checkNotNull(second.longAttribute(INITIAL_SEQ))
                val firstLastSeq = first.events.orEmpty().maxOf { checkNotNull(it.longAttribute(SEQ)) }
                assertTrue(initialSeq >= firstLastSeq + 2)

                // every state with a value opens the part, so the part reads alone
                assertTrue(second.initialValues().keys.containsAll(setOf(NAME, "test", "power", SCREEN)))

                // the next part's opening number less what changed between the parts meets the part before
                val notInSession = second.attributes.orEmpty()
                    .filter { it.key?.startsWith("emb.app.state.not_in_session_count.") == true }
                    .sumOf { checkNotNull(it.data).toLong() }
                val firstDropped = first.longAttribute("emb.app.state.dropped_changes") ?: 0
                assertEquals(firstLastSeq + firstDropped, initialSeq - notInSession)
            },
        )
    }

    @Test
    fun `first part's not-in-session counts cover changes since process start`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                reportTestV2("before-1")
                clock.tick()
                reportTestV2("before-2")
                recordSession()
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                // the state's first value and the two changes after it
                assertEquals("3", changeLog.attribute("emb.app.state.not_in_session_count.$NAME"))
                assertEquals("before-2", changeLog.initialValues()[NAME])
                assertEquals(emptyList<Any>(), changeLog.changesOf(NAME))
            },
        )
    }

    @Test
    fun `emb-states trace and span ids derive deterministically from the session part id`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession { reportTestV2("first") }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val digest = MessageDigest.getInstance("SHA-256").digest("states:${envelope.getSessionPartId()}".toByteArray())
                val hex = digest.joinToString("") { "%02x".format(it) }
                assertEquals(hex.substring(0, 32), changeLog.traceId)
                assertEquals(hex.substring(32, 48), changeLog.spanId)
                assertEquals("0000000000000000", changeLog.parentSpanId)
                assertEquals("state", changeLog.attribute("emb.type"))
                assertEquals("true", changeLog.attribute("emb.private"))
                assertEquals(envelope.getSessionPartId(), changeLog.attribute("emb.session_part_id"))
            },
        )
    }

    @Test
    fun `oversized values are truncated in both log attributes and change events`() {
        val long = "a".repeat(2500)
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2(long)
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val cut = "a".repeat(1997) + "..."
                assertEquals(cut, getSingleSessionEnvelope().changeLog().changesOf(NAME).single().attribute(NEW_VALUE))
                assertEquals(cut, allLogs().single { it.body == "after" }.packedValues()[NAME])
            },
        )
    }

    @Test
    fun `state value keys use the reserved prefix and end with the state name`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    repeat(LIMIT + 1) { i -> findDataSource<TestStateDataSource>().onStateChange("value-$i", clock.tick()) }
                }
                reportTestV2("between")
                recordSession()
            },
            assertAction = {
                val stateNames = setOf(NAME, "test", "power", SCREEN, "lazy-init")
                getSessionEnvelopes(2).map { it.changeLog() }.forEach { changeLog ->
                    changeLog.attributes.orEmpty().mapNotNull { it.key }
                        .filter { key -> stateNames.any { key.endsWith(".$it") } }
                        .forEach { key -> assertTrue(key, key.startsWith("emb.app.state.")) }
                }
            },
        )
    }

    @Test
    fun `telemetry created between closely spaced changes gets the earlier sequence number`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    embrace.logInfo("between")
                    val span = embrace.startSpan("between")
                    clock.tick(1)
                    findDataSource<TestStateDataSource>().onStateChange("second", clock.now())
                    clock.tick(1)
                    span.stop()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val firstSeq = checkNotNull(changeLog.changesOf(NAME).single().longAttribute(SEQ))
                val secondSeq = checkNotNull(changeLog.changesOf("test").single().longAttribute(SEQ))
                assertTrue(secondSeq > firstSeq)
                assertEquals(firstSeq, allLogs().single { it.body == "between" }.seq())
                val span = envelope.spanNamed("between")
                assertEquals(firstSeq, span.longAttribute(SEQ))
                assertEquals(secondSeq, span.longAttribute(END_SEQ))
            },
        )
    }

    @Test
    fun `change log replay up to a log's seq reproduces its packed values`() {
        testRule.runTest(
            instrumentedConfig = NETWORK_CAPTURED,
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    repeat(5) { i ->
                        reportTestV2("v2-$i")
                        embrace.logInfo("log-$i-a")
                        findDataSource<TestStateDataSource>().onStateChange("t-$i", clock.tick())
                        simulateConnectionTypeChange(if (i % 2 == 0) ConnectionType.WIFI else ConnectionType.WAN, true)
                        embrace.logInfo("log-$i-b")
                    }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val logs = allLogs().filter { it.body?.startsWith("log-") == true }
                assertEquals(10, logs.size)
                logs.forEach { log -> assertEquals(log.body, changeLog.valuesAt(checkNotNull(log.seq())), log.packedValues()) }
            },
        )
    }

    @Test
    fun `span start and end seq values resolve against change log events`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("at-start")
                    val changed = embrace.startSpan("changed")
                    val unchanged = embrace.startSpan("unchanged")
                    clock.tick()
                    unchanged.stop()
                    reportTestV2("in-between")
                    clock.tick()
                    reportTestV2("at-end")
                    clock.tick()
                    changed.stop()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val changed = envelope.spanNamed("changed")
                assertEquals("at-start", changeLog.valuesAt(checkNotNull(changed.longAttribute(SEQ)))[NAME])
                assertEquals("at-end", changeLog.valuesAt(checkNotNull(changed.longAttribute(END_SEQ)))[NAME])
                val between = changeLog.changesOf(NAME).map { checkNotNull(it.longAttribute(SEQ)) }
                    .filter { it > checkNotNull(changed.longAttribute(SEQ)) && it <= checkNotNull(changed.longAttribute(END_SEQ)) }
                assertEquals(2, between.size)

                val unchanged = envelope.spanNamed("unchanged")
                assertEquals(changed.longAttribute(SEQ), unchanged.longAttribute(SEQ))
                assertNull(unchanged.attribute(END_SEQ))
            },
        )
    }

    @Test
    fun `part change creates no per-state span and logs carry a single packed attribute`() {
        testRule.runTest(
            instrumentedConfig = NETWORK_CAPTURED,
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    embrace.logInfo("after")
                }
                recordSession()
            },
            assertAction = {
                getSessionEnvelopes(2).forEach { envelope ->
                    val stateSpans = envelope.data.spans.orEmpty().filter { it.name?.startsWith("emb-state") == true }
                    assertEquals(listOf("emb-states"), stateSpans.map { it.name })
                }
                val log = allLogs().single { it.body == "after" }
                val stateKeys = log.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith("emb.app.state.") }
                assertEquals(listOf("emb.app.state.packed", SEQ), stateKeys)
                assertTrue(log.packedValues().size >= 5)
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.state.") == true })
            },
        )
    }

    @Test
    fun `event bus subscribers observe each posted update`() {
        val seen = mutableListOf<String>()
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                eventBus.addHandler(StateChannels.UPDATES) { update ->
                    if (update.declaration.name == NAME) {
                        seen.add("${update.value.text}+${update.droppedChanges}")
                    }
                }
                recordSession {
                    reportTestV2("a")
                    reportTestV2("a")
                    reportTestV2("b", droppedChanges = 1)
                    reportTestV2("b", droppedChanges = 2)
                }
            },
            assertAction = {
                assertEquals(listOf("a+0", "b+1", "b+2"), seen)
                assertEquals(listOf("a", "b"), getSingleSessionEnvelope().changeLog().changesOf(NAME).map { it.attribute(NEW_VALUE) })
            },
        )
    }

    /**
     * Every log in every log payload delivered so far.
     */
    private fun EmbracePayloadAssertionInterface.allLogs(): List<Log> =
        getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }

    private companion object {
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val INITIAL_SEQ = "emb.app.state.initial_seq"
        const val SCREEN = "screen-automatic"
        const val LIMIT = 100
        const val GLOBAL_LIMIT = 10_000
        const val ONE_HOUR_MS = 3_600_000L
        const val NANOS_PER_MS = 1_000_000L
    }
}
