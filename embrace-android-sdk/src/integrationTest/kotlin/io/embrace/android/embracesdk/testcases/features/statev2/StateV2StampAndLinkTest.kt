package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.StressStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.opentelemetry.kotlin.logging.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

/**
 * What a log's stamp and a span's numbers say about state, and how the app's own exporters see the same telemetry.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2StampAndLinkTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    private val logExporter = FakeLogRecordExporter()
    private val generated = TestStateValue.SystemValue("generated")

    private fun EmbracePreSdkStartInterface.addLogExporter() {
        embrace.addLogRecordExporter(logExporter)
    }

    private fun Envelope<LogPayload>.logs(): List<Log> = data.logs.orEmpty()

    private fun Envelope<LogPayload>.log(body: String): Log = logs().single { it.body == body }

    private fun Envelope<SessionPartPayload>.span(name: String): Span = checkNotNull(data.spans?.single { it.name == name })

    private fun Log.stamp(): Map<String, String> = unpack(checkNotNull(attr(StateAttributes.PACKED)))

    private fun Log.seqNumber(): Long = checkNotNull(attr(StateAttributes.SEQ)).toLong()

    private fun Span.seqNumber(): Long? = attr(StateAttributes.SEQ)?.toLong()

    private fun Span.endSeqNumber(): Long? = attr(StateAttributes.END_SEQ)?.toLong()

    private fun Span.eventSeqOf(name: String, value: String): Long =
        stateEvents().single { it.name == "emb-state-$name" && it.attr(StateAttributes.NEW_VALUE) == value }.seq()

    private fun EmbraceActionInterface.report(value: Any, timeMs: Long = clock.now()) {
        findDataSource<TestStateDataSource>().onStateChange(value, timeMs)
    }

    private fun Map<String, Any>.str(key: String): String? = this[key]?.toString()

    @Test
    fun `a change shows in the next log, in a span started after it and in the opening values of the next part`() {
        var first: Span? = null
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    report("changed")
                    embrace.logInfo("after the change")
                    embrace.startSpan("after-span")?.stop()
                }
                recordSession {
                    embrace.logInfo("later part")
                }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val changeLog = parts[0].requireChangeLog()
                val seq = changeLog.eventSeqOf("test", "changed")
                first = changeLog
                val log = getSingleLogEnvelope().logs().single { it.body == "after the change" }
                assertEquals("changed", log.stamp()["test"])
                assertEquals(seq, log.seqNumber())
                assertEquals(seq, parts[0].span("after-span").seqNumber())
                assertEquals("changed", parts[1].requireChangeLog().attr("emb.app.state.initial_value.test"))
            },
        )
        assertNotNull(first)
    }

    @Test
    fun `changes reported on several threads are numbered distinctly and each log shows one moment`() {
        val logCount = 30
        val perStress = 100
        val perTest = 40
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val stress = findDataSource<StressStateDataSource>()
                    val test = findDataSource<TestStateDataSource>()
                    val now = clock.now()
                    val barrier = CyclicBarrier(5)
                    val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
                    fun worker(block: () -> Unit) = thread {
                        try {
                            barrier.await()
                            block()
                        } catch (t: Throwable) {
                            failures.add(t)
                        }
                    }
                    val threads = listOf(
                        worker { repeat(perStress) { stress.onStateChange("s1-$it", now) } },
                        worker { repeat(perStress) { stress.onStateChange("s2-$it", now) } },
                        worker { repeat(perTest) { test.onStateChange("t1-$it", now) } },
                        worker { repeat(perTest) { test.onStateChange("t2-$it", now) } },
                        worker { repeat(logCount) { embrace.logInfo("log-$it") } },
                    )
                    threads.forEach { it.join() }
                    assertTrue(failures.joinToString { it.toString() }, failures.isEmpty())
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val events = changeLog.stateEvents()
                val numbers = events.map { it.seq() }
                assertEquals(numbers.distinct(), numbers)
                assertEquals(numbers.sorted(), numbers)
                assertEquals(perStress * 2, events.count { it.name == "emb-state-stress" })
                assertEquals(perTest * 2, events.count { it.name == "emb-state-test" })
                val reported = events.filter { it.name == "emb-state-test" }.map { it.attr(StateAttributes.NEW_VALUE) }.toSet()
                assertEquals((0 until perTest).flatMap { listOf("t1-$it", "t2-$it") }.toSet(), reported)

                val logs = getSingleLogEnvelope().logs().filter { it.body?.startsWith("log-") == true }
                assertEquals(logCount, logs.size)
                logs.forEach { log ->
                    assertEquals(changeLog.valuesAt(log.seqNumber()), log.stamp())
                }
            },
        )
    }

    @Test
    fun `a change reported with an earlier time is an event at that time numbered after earlier recordings`() {
        var early = 0L
        var late = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    late = clock.now()
                    early = late - 20
                    report("recorded-first", late)
                    report("recorded-second", early)
                    embrace.logInfo("check")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val first = changeLog.stateEvents().single { it.attr(StateAttributes.NEW_VALUE) == "recorded-first" }
                val second = changeLog.stateEvents().single { it.attr(StateAttributes.NEW_VALUE) == "recorded-second" }
                assertEquals(late.millisToNanos(), first.timestampNanos)
                assertEquals(early.millisToNanos(), second.timestampNanos)
                assertTrue(second.seq() > first.seq())
                assertEquals("recorded-second", getSingleLogEnvelope().log("check").stamp()["test"])
            },
        )
    }

    @Test
    fun `a change reported with a time outside the process is not listed, not applied and is counted`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    report("kept")
                    report("before-start-zero", 0L)
                    report("before-start-day", clock.now() - 24 * 60 * 60 * 1000L)
                    report("in-the-future", clock.now() + 5000L)
                    embrace.logInfo("check")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val values = changeLog.stateEvents().map { it.attr(StateAttributes.NEW_VALUE) }
                assertTrue(values.contains("kept"))
                listOf("before-start-zero", "before-start-day", "in-the-future").forEach {
                    assertFalse(it, values.contains(it))
                }
                assertEquals("kept", getSingleLogEnvelope().log("check").stamp()["test"])
                val sessionSpan = checkNotNull(part.getSessionPartSpan())
                assertEquals("3", sessionSpan.attr("emb.private.applied_limit.state_change_time.drop"))
            },
        )
    }

    @Test
    fun `every log has a value for every state from the start and generated values are marked`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addLogExporter() },
            testCaseAction = {
                embrace.logInfo("early")
                recordSession {
                    report(generated)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val log = getSingleLogEnvelope().log("early")
                val packed = checkNotNull(log.attr(StateAttributes.PACKED))
                val stamp = unpack(packed)
                listOf("network", "power", "screen-automatic", "test", "lazy-init", "stress").forEach {
                    assertTrue("no value for $it in $packed", stamp.containsKey(it))
                }
                assertEquals(changeLog.attr(StateAttributes.INITIAL_VALUE_PREFIX + "network"), stamp["network"])
                assertTrue(packed, packed.contains("network="))
                assertFalse(packed, packed.contains("network~"))
                assertEquals("Initializing", stamp["screen-automatic"])
                assertTrue(packed, packed.contains("screen-automatic~Initializing"))

                val exported = logExporter.exportedLogs.single { it.body == "early" }.attributes
                assertEquals("system", exported.str("emb.app.state.value_type.screen-automatic"))
                assertFalse(exported.containsKey("emb.app.state.value_type.network"))

                val event = changeLog.stateEvents().single { it.name == "emb-state-test" }
                assertEquals("system", event.attr(StateAttributes.NEW_VALUE_TYPE))
            },
        )
    }

    @Test
    fun `replaying the change log up to a log's number gives the log's values, also past a state's limit`() {
        var lastValue = ""
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    report("one")
                    clock.tick(5)
                    report("two")
                    embrace.logInfo("plain")
                }
                recordSession {
                    repeat(105) {
                        lastValue = "v$it"
                        report(lastValue)
                        clock.tick(1)
                    }
                    embrace.logInfo("past limit")
                }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val logs = getSingleLogEnvelope().logs()

                val plainLog = logs.single { it.body == "plain" }
                val firstLog = parts[0].requireChangeLog()
                assertEquals(firstLog.valuesAt(plainLog.seqNumber()), plainLog.stamp())
                assertTrue(firstLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.FINAL_SEQ_PREFIX) == true })
                assertEquals("two", plainLog.stamp()["test"])

                val limitLog = logs.single { it.body == "past limit" }
                val secondLog = parts[1].requireChangeLog()
                assertEquals(lastValue, limitLog.stamp()["test"])
                assertNotEquals(lastValue, secondLog.valuesAt(limitLog.seqNumber())["test"])
                assertNotNull(secondLog.attr("${StateAttributes.FINAL_SEQ_PREFIX}test"))
                assertEquals(100, secondLog.stateEvents().count { it.name == "emb-state-test" })
            },
        )
    }

    @Test
    fun `a span carries the numbers at its start and end and the change log gives the values`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    report("a")
                    val both = checkNotNull(embrace.startSpan("both"))
                    val quiet = checkNotNull(embrace.startSpan("quiet"))
                    clock.tick(10)
                    quiet.stop()
                    report("b")
                    clock.tick(10)
                    both.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val both = part.span("both")
                val start = checkNotNull(both.seqNumber())
                val end = checkNotNull(both.endSeqNumber())
                assertEquals("a", changeLog.valuesAt(start)["test"])
                assertEquals("b", changeLog.valuesAt(end)["test"])
                assertEquals(changeLog.eventSeqOf("test", "a"), start)
                assertEquals(changeLog.eventSeqOf("test", "b"), end)
                val quiet = part.span("quiet")
                assertEquals(start, quiet.seqNumber())
                assertNull(quiet.endSeqNumber())
            },
        )
    }

    @Test
    fun `a span recorded after the fact gets the numbers that held at its own times`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    report("c1")
                    val t1 = clock.now()
                    clock.tick(10)
                    report("c2")
                    clock.tick(10)
                    report("c3")
                    clock.tick(10)
                    embrace.recordCompletedSpan("after-fact", t1 + 5, t1 + 15)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val span = part.span("after-fact")
                assertEquals(changeLog.eventSeqOf("test", "c1"), span.seqNumber())
                assertEquals(changeLog.eventSeqOf("test", "c2"), span.endSeqNumber())
            },
        )
    }

    @Test
    fun `a span that starts before the last 64 changes carries neither number`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    report("first")
                    val oldStart = clock.now()
                    repeat(70) {
                        clock.tick(1)
                        report("n$it")
                    }
                    val span = checkNotNull(embrace.startSpan("too-old", startTimeMs = oldStart))
                    clock.tick(1)
                    report("while-open")
                    clock.tick(1)
                    span.stop()
                    val recent = checkNotNull(embrace.startSpan("recent"))
                    recent.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val old = part.span("too-old")
                assertNull(old.seqNumber())
                assertNull(old.endSeqNumber())
                assertNotNull(part.span("recent").seqNumber())
            },
        )
    }

    @Test
    fun `changes a millisecond apart get different numbers and telemetry between them has the first`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    report("first")
                    embrace.logInfo("between")
                    checkNotNull(embrace.startSpan("between-span")).stop()
                    clock.tick(1)
                    findDataSource<StressStateDataSource>().onStateChange("second", clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val first = changeLog.eventSeqOf("test", "first")
                val second = changeLog.eventSeqOf("stress", "second")
                assertNotEquals(first, second)
                assertEquals(first, getSingleLogEnvelope().log("between").seqNumber())
                val span = part.span("between-span")
                assertEquals(first, span.seqNumber())
                assertNull(span.endSeqNumber())
            },
        )
    }

    @Test
    fun `embrace's copy of a log has one packed attribute and the app's copy has per state attributes`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addLogExporter() },
            testCaseAction = {
                recordSession {
                    report("x")
                    embrace.logInfo("counted")
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().log("counted")
                val keys = log.attributes.orEmpty().mapNotNull { it.key }
                assertEquals(1, keys.count { it == StateAttributes.PACKED })
                assertEquals(1, keys.count { it == StateAttributes.SEQ })
                assertTrue(keys.none { it.startsWith(StateAttributes.VALUE_PREFIX) })
                assertTrue(keys.none { it.startsWith(StateAttributes.VALUE_TYPE_PREFIX) })

                val exported = logExporter.exportedLogs.single { it.body == "counted" }.attributes
                assertFalse(exported.containsKey(StateAttributes.PACKED))
                assertEquals("x", exported.str("emb.app.state.value.test"))
                assertEquals(log.stamp()["network"], exported.str("emb.app.state.value.network"))
                assertEquals(log.seqNumber().toString(), exported.str(StateAttributes.SEQ))
            },
        )
    }

    @Test
    fun `attributes an app sets under the state prefix on its logs and spans do not reach embrace`() {
        lateinit var logger: Logger
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addLogExporter() },
            testCaseAction = {
                logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    report("real")
                    embrace.logMessage(
                        "via-sdk",
                        Severity.INFO,
                        mapOf(
                            "emb.app.state.custom" to "app-value",
                            StateAttributes.PACKED to "app-packed",
                            "emb.app.state.value.test" to "app-test",
                        ),
                    )
                    logger.emit(body = "via-otel") {
                        setStringAttribute("emb.app.state.custom", "app-value")
                        setStringAttribute(StateAttributes.PACKED, "app-packed")
                        setStringAttribute("emb.app.state.value.test", "app-test")
                    }
                    val span = checkNotNull(embrace.startSpan("app-span"))
                    assertFalse(span.addAttribute("emb.app.state.custom", "app-value"))
                    assertFalse(span.addAttribute(StateAttributes.SEQ, "999"))
                    span.stop()
                }
            },
            assertAction = {
                val envelope = getSingleLogEnvelope()
                listOf("via-sdk", "via-otel").forEach { body ->
                    val log = envelope.log(body)
                    assertNull(body, log.attr("emb.app.state.custom"))
                    assertNull(body, log.attr("emb.app.state.value.test"))
                    assertEquals(body, "real", log.stamp()["test"])
                    val exported = logExporter.exportedLogs.single { it.body == body }.attributes
                    assertEquals(body, "", exported.str("emb.app.state.custom"))
                    assertEquals(body, "", exported.str(StateAttributes.PACKED))
                    assertEquals(body, "real", exported.str("emb.app.state.value.test"))
                }
                val span = getSingleSessionEnvelope().span("app-span")
                assertNull(span.attr("emb.app.state.custom"))
                assertNotEquals("999", span.attr(StateAttributes.SEQ))
            },
        )
    }

    @Test
    fun `the time a log was logged is added only to logs given a time, with the feature on`() {
        assertObservedTime(stateV2RemoteConfig())
    }

    @Test
    fun `the time a log was logged is added only to logs given a time, with the feature off`() {
        assertObservedTime(stateV2RemoteConfig(pct = 0f))
    }

    private fun assertObservedTime(config: io.embrace.android.embracesdk.internal.config.remote.RemoteConfig) {
        lateinit var logger: Logger
        var nowNanos = 0L
        val key = StateAttributes.OBSERVED_TIME
        testRule.runTest(
            persistedRemoteConfig = config,
            preSdkStartAction = { addLogExporter() },
            testCaseAction = {
                logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    clock.tick(100)
                    nowNanos = clock.now().millisToNanos()
                    logger.emit(body = "with-time", timestamp = nowNanos)
                    logger.emit(body = "with-time-and-key", timestamp = nowNanos) { setStringAttribute(key, "777") }
                    logger.emit(body = "no-time")
                    logger.emit(body = "no-time-with-key") { setStringAttribute(key, "777") }
                }
            },
            assertAction = {
                val envelope = getSingleLogEnvelope()
                assertEquals(nowNanos.toString(), envelope.log("with-time").attr(key))
                assertEquals(nowNanos.toString(), envelope.log("with-time-and-key").attr(key))
                assertNull(envelope.log("no-time").attr(key))
                assertNull(envelope.log("no-time-with-key").attr(key))
                val exported = logExporter.exportedLogs.associateBy { it.body }
                assertNull(checkNotNull(exported["with-time"]).attributes[key])
                assertEquals("777", checkNotNull(exported["with-time-and-key"]).attributes.str(key))
                assertNull(checkNotNull(exported["no-time"]).attributes[key])
                assertEquals("777", checkNotNull(exported["no-time-with-key"]).attributes.str(key))
            },
        )
    }

    @Test
    fun `a state that did not change adds only an opening value and a change adds one event`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    report("only")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val attributes = changeLog.attributes.orEmpty()
                listOf("power", "stress", "lazy-init", "test").forEach { name ->
                    assertEquals(name, 1, attributes.count { it.key == StateAttributes.INITIAL_VALUE_PREFIX + name })
                }
                listOf("power", "stress", "lazy-init").forEach { name ->
                    assertEquals(name, 0, changeLog.stateEvents().count { it.name == "emb-state-$name" })
                }
                assertEquals("UNKNOWN", changeLog.attr(StateAttributes.INITIAL_VALUE_PREFIX + "test"))
                val events = changeLog.stateEvents().filter { it.name == "emb-state-test" }
                assertEquals(1, events.size)
                assertEquals("only", events.single().attr(StateAttributes.NEW_VALUE))
            },
        )
    }
}
