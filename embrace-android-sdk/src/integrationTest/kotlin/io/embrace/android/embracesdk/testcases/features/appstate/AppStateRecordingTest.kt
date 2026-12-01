package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.api.common.AttributeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateRecordingTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `a part's change log orders its changes in a single sequence referenced by logs and spans`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    source.onStateChange("a", clock.now())
                    clock.tick(100)
                    embrace.logInfo("after a")
                    val span = checkNotNull(embrace.startSpan("work"))
                    clock.tick(100)
                    source.onStateChange("b", clock.now())
                    clock.tick(100)
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                assertEquals(EmbType.State.value, changeLog.attr(EmbType.State.key))
                assertEquals("true", changeLog.attr("emb.private"))

                val tests = changeLog.listedChanges().filter { it.name == "test" }
                assertEquals(listOf("a", "b"), tests.map { it.value })
                val seqs = changeLog.listedChanges().map { it.seq }
                assertEquals(seqs.sorted(), seqs)
                assertTrue(checkNotNull(changeLog.attr(AppStateKeys.INITIAL_SEQ)).toLong() < seqs.first())

                val log = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "after a" }
                val logSeq = checkNotNull(log.attr(AppStateKeys.SEQ)).toLong()
                assertEquals(tests[0].seq, logSeq)
                val stamped = unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))
                assertEquals("a", stamped["test"]?.first)
                assertEquals(changeLog.valuesAt(logSeq), stamped.mapValues { it.value.first })
                assertNull(log.attr(AppStateKeys.VALUE + "test"))

                val span = part.findSpanByName("work")
                assertEquals(tests[0].seq.toString(), span.attr(AppStateKeys.SEQ))
                assertEquals(tests[1].seq.toString(), span.attr(AppStateKeys.END_SEQ))
            },
            otelExportAssertion = {
                val events = awaitLogs(2) { it.attributes.get(AttributeKey.stringKey(AppStateKeys.NAME)) == "test" }
                assertEquals(listOf("a", "b"), events.map { it.attributes.get(AttributeKey.stringKey(AppStateKeys.NEW_VALUE)) })
                assertEquals(
                    listOf("UNKNOWN", "a"),
                    events.map { it.attributes.get(AttributeKey.stringKey(AppStateKeys.PREVIOUS_VALUE)) },
                )
                val log = awaitLogs(1) { it.bodyValue?.asString() == "after a" }.single()
                assertEquals("a", log.attributes.get(AttributeKey.stringKey(AppStateKeys.VALUE + "test")))
                assertNull(log.attributes.get(AttributeKey.stringKey(AppStateKeys.PACKED)))
            },
        )
    }

    @Test
    fun `changes from concurrent threads are all recorded in order and logs from those threads get consistent stamps`() {
        assumeRecordedState(otelSdkMode)
        val threadCount = 4
        val perThread = 20
        val expectedValues = (0 until threadCount).flatMap { t -> (0 until perThread).map { i -> "thread$t-value$i" } }
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    val failures = ConcurrentLinkedQueue<Throwable>()
                    val threads = (0 until threadCount).map { t ->
                        Thread {
                            try {
                                repeat(perThread) { i ->
                                    source.onStateChange("thread$t-value$i", clock.now())
                                    embrace.logInfo("threaded-$t-$i")
                                }
                            } catch (exc: Throwable) {
                                failures.add(exc)
                            }
                        }
                    }
                    threads.forEach(Thread::start)
                    threads.forEach(Thread::join)
                    assertEquals(emptyList<Throwable>(), failures.toList())
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val changes = changeLog.listedChanges().filter { it.name == "test" }
                assertEquals(expectedValues.toSet(), changes.map { it.value }.toSet())
                assertEquals(expectedValues.size, changes.size)

                val seqs = changes.map { it.seq }
                assertEquals("numbers are distinct and increasing", seqs.distinct().sorted(), seqs)
                (0 until threadCount).forEach { t ->
                    val own = changes.filter { it.value.startsWith("thread$t-") }.map { it.value }
                    assertEquals("a thread's own changes keep their order", (0 until perThread).map { "thread$t-value$it" }, own)
                }

                val logs = getDeliveredLogs(threadCount * perThread) { it.body?.startsWith("threaded-") == true }
                logs.forEach { log ->
                    val logSeq = checkNotNull(log.attr(AppStateKeys.SEQ)).toLong()
                    val stamped = unpack(checkNotNull(log.attr(AppStateKeys.PACKED))).mapValues { it.value.first }
                    assertEquals("stamp of ${log.body}", changeLog.valuesAt(logSeq), stamped)
                }
            },
        )
    }

    @Test
    fun `several states changing on several threads while another thread logs never give a log a torn stamp`() {
        assumeRecordedState(otelSdkMode)
        val declarations = (0 until 4).map { StateDeclaration("shared$it", 100, emptyList(), null) }
        val perState = 20
        val logCount = 80
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                declarations.forEach { eventBus.emit(StateDeclaration.KEY, it) }
                recordSession {
                    val failures = ConcurrentLinkedQueue<Throwable>()
                    val changers = declarations.map { declaration ->
                        Thread {
                            try {
                                repeat(perState) { i ->
                                    val update = StateUpdate(declaration, "${declaration.name}-$i", false, clock.now(), emptyMap(), 0)
                                    eventBus.emit(StateUpdate.KEY, update)
                                }
                            } catch (exc: Throwable) {
                                failures.add(exc)
                            }
                        }
                    }
                    val logger = Thread {
                        try {
                            repeat(logCount) { i -> embrace.logInfo("stamped-$i") }
                        } catch (exc: Throwable) {
                            failures.add(exc)
                        }
                    }
                    val all = changers + logger
                    all.forEach(Thread::start)
                    all.forEach(Thread::join)
                    assertEquals(emptyList<Throwable>(), failures.toList())
                    embrace.logInfo("stamped-final")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                declarations.forEach { declaration ->
                    val listed = changeLog.listedChanges().filter { it.name == declaration.name }.map { it.value }
                    assertEquals((0 until perState).map { "${declaration.name}-$it" }, listed)
                }

                val logs = getDeliveredLogs(logCount + 1) { it.body?.startsWith("stamped-") == true }
                val final = logs.single { it.body == "stamped-final" }
                assertEquals(
                    declarations.associate { it.name to "${it.name}-${perState - 1}" },
                    unpack(checkNotNull(final.attr(AppStateKeys.PACKED))).mapValues { it.value.first }
                        .filterKeys { key -> declarations.any { it.name == key } },
                )
                logs.forEach { log ->
                    val logSeq = checkNotNull(log.attr(AppStateKeys.SEQ)).toLong()
                    val stamped = unpack(checkNotNull(log.attr(AppStateKeys.PACKED))).mapValues { it.value.first }
                    assertEquals("stamp of ${log.body}", changeLog.valuesAt(logSeq), stamped)
                }
            },
        )
    }

    @Test
    fun `a span recorded with its own times gets the numbers of the changes before its start and its end, and a time equal to a change counts as after it`() {
        assumeRecordedState(otelSdkMode)
        var base = 0L
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    base = clock.now()
                    source.onStateChange("a", base)
                    clock.tick(100)
                    source.onStateChange("b", clock.now())
                    clock.tick(100)
                    source.onStateChange("c", clock.now())
                    clock.tick(100)
                    // starts between a and b, ends after c
                    embrace.recordCompletedSpan("between-changes", base + 50, base + 250)
                    // starts exactly when b was recorded and ends exactly when c was
                    embrace.recordCompletedSpan("at-changes", base + 100, base + 200)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val seqs = part.changeLog().listedChanges().filter { it.name == "test" }.associate { it.value to it.seq.toString() }

                val between = part.findSpanByName("between-changes")
                assertEquals(seqs["a"], between.attr(AppStateKeys.SEQ))
                assertEquals(seqs["c"], between.attr(AppStateKeys.END_SEQ))

                val at = part.findSpanByName("at-changes")
                assertEquals(seqs["b"], at.attr(AppStateKeys.SEQ))
                assertEquals(seqs["c"], at.attr(AppStateKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `a span recorded with a start time older than the last 64 changes has no numbers at all`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    val start = clock.now()
                    repeat(70) { i ->
                        clock.tick(10)
                        source.onStateChange("value$i", clock.now())
                    }
                    val lastChangeMs = clock.now()
                    clock.tick(10)
                    embrace.recordCompletedSpan("too-old", start, clock.now())
                    embrace.recordCompletedSpan("within-window", lastChangeMs, clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val last = part.changeLog().listedChanges().last { it.name == "test" }
                assertEquals("value69", last.value)

                val tooOld = part.findSpanByName("too-old")
                assertNull(tooOld.attr(AppStateKeys.SEQ))
                assertNull(tooOld.attr(AppStateKeys.END_SEQ))

                val recent = part.findSpanByName("within-window")
                assertEquals(last.seq.toString(), recent.attr(AppStateKeys.SEQ))
                assertNull(recent.attr(AppStateKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `a live span stopped with an end time older than the last 64 changes keeps its start number and gets no end number`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    source.onStateChange("before-start", clock.now())
                    val span = checkNotNull(embrace.startSpan("stopped-in-the-past"))
                    val startMs = clock.now()
                    repeat(70) { i ->
                        clock.tick(10)
                        source.onStateChange("value$i", clock.now())
                    }
                    span.stop(endTimeMs = startMs + 1)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val before = part.changeLog().listedChanges().single { it.value == "before-start" }
                val span = part.findSpanByName("stopped-in-the-past")
                assertEquals(before.seq.toString(), span.attr(AppStateKeys.SEQ))
                assertNull(span.attr(AppStateKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `two changes made a millisecond apart get different numbers that a log and a span between them carry`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    source.onStateChange("first", clock.now())
                    clock.tick(1)
                    embrace.logInfo("between")
                    val span = checkNotNull(embrace.startSpan("between-span"))
                    source.onStateChange("second", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val tests = part.changeLog().listedChanges().filter { it.name == "test" }
                assertEquals(listOf("first", "second"), tests.map { it.value })
                assertNotEquals(tests[0].seq, tests[1].seq)
                assertEquals(1_000_000L, tests[1].timeNanos - tests[0].timeNanos)

                val log = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "between" }
                assertEquals(tests[0].seq, checkNotNull(log.attr(AppStateKeys.SEQ)).toLong())
                assertEquals("first", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)

                val span = part.findSpanByName("between-span")
                assertEquals(tests[0].seq.toString(), span.attr(AppStateKeys.SEQ))
                assertEquals(tests[1].seq.toString(), span.attr(AppStateKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `a change timed before an earlier recorded one is listed at its own time with a higher number and impossible times are refused`() {
        assumeRecordedState(otelSdkMode)
        var recentTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    source.onStateChange("later-timed", clock.now())
                    clock.tick(10)
                    recentTimeMs = clock.now() - 50
                    source.onStateChange("earlier-timed", recentTimeMs)

                    source.onStateChange("from-the-future", clock.now() + 10_000)
                    source.onStateChange("before-the-process", 1L)
                    embrace.logInfo("after refused reports")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val tests = part.changeLog().listedChanges().filter { it.name == "test" }
                assertEquals(listOf("later-timed", "earlier-timed"), tests.map { it.value })
                assertTrue(tests[1].seq > tests[0].seq)
                assertEquals(recentTimeMs * 1_000_000L, tests[1].timeNanos)
                assertTrue(tests[1].timeNanos < tests[0].timeNanos)

                val log = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "after refused reports" }
                assertEquals("earlier-timed", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals(tests[1].seq, checkNotNull(log.attr(AppStateKeys.SEQ)).toLong())
            },
        )
    }

    @Test
    fun `the change log span's ids come from a SHA-256 digest of states-colon-part-id`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = { recordSession { embrace.logInfo("ids") } },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val partId = checkNotNull(part.findSessionPartSpan().attributes.value(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertTrue(partId, partId.matches(Regex("[0-9A-F]{32}")))
                val hash = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val hex = hash.joinToString("") { "%02x".format(it) }
                val changeLog = part.changeLog()
                assertEquals(hex.substring(0, 32), changeLog.traceId)
                assertEquals(hex.substring(32, 48), changeLog.spanId)
            },
        )
    }

    @Test
    fun `logs from the app's OpenTelemetry logger and private SDK logs are stamped too`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                val destination = source.instrumentationArgs().destination
                recordSession {
                    source.onStateChange("stamped", clock.now())
                    embrace.getOpenTelemetryKotlin().loggerProvider.getLogger("app-logger").emit(body = "through the API")
                    destination.addLog(SchemaType.Log(TelemetryAttributes()), LogSeverity.INFO, "marked private", true, null)
                }
            },
            assertAction = {
                val logs = getDeliveredLogs(2) { it.body == "through the API" || it.body == "marked private" }
                logs.forEach { log ->
                    assertEquals(log.body, "stamped", unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))["test"]?.first)
                    assertNotNull(log.body, log.attr(AppStateKeys.SEQ))
                }
            },
        )
    }

    @Test
    fun `a new value is visible on the following log, span and part`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    embrace.logInfo("before change")
                    source.onStateChange("changed", clock.now())
                    embrace.logInfo("after change")
                    checkNotNull(embrace.startSpan("after-change-span")).stop()
                }
                recordSession {}
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val first = parts[0]
                val change = first.changeLog().listedChanges().single { it.name == "test" }

                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                val before = logs.single { it.body == "before change" }
                val after = logs.single { it.body == "after change" }
                assertEquals("UNKNOWN", unpack(checkNotNull(before.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals("changed", unpack(checkNotNull(after.attr(AppStateKeys.PACKED)))["test"]?.first)
                assertEquals(change.seq, checkNotNull(after.attr(AppStateKeys.SEQ)).toLong())

                val span = first.findSpanByName("after-change-span")
                assertEquals(change.seq.toString(), span.attr(AppStateKeys.SEQ))
                assertNull(span.attr(AppStateKeys.END_SEQ))

                val second = parts[1].changeLog()
                assertEquals("changed", second.attr(AppStateKeys.INITIAL_VALUE + "test"))
                assertEquals(first.changeLog().listedChanges().maxOf { it.seq }.toString(), second.attr(AppStateKeys.INITIAL_SEQ))
            },
        )
    }

    @Test
    fun `attributes a state did not declare are left off its change and a reported value cannot be spoofed`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange(
                        "real",
                        clock.now(),
                        mapOf(AppStateKeys.NEW_VALUE to "spoof", "foo" to "bar"),
                    )
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val event = checkNotNull(changeLog.events).single { it.name == "emb-state-test" }
                assertEquals("real", event.attributes.value(AppStateKeys.NEW_VALUE))
                assertEquals(setOf(AppStateKeys.SEQ, AppStateKeys.NEW_VALUE), event.attributes.keys())
            },
        )
    }

    @Test
    fun `a change carries at most seven declared keys, and keys equal once cut to length count as one`() {
        assumeRecordedState(otelSdkMode)
        val long = "k".repeat(1_000)
        val keys = listOf("${long}first", "${long}second", AppStateKeys.STEM + "spoof") + (1..8).map { "key-$it" }
        val declaration = StateDeclaration("keyed", 100, keys, null)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                eventBus.emit(StateDeclaration.KEY, declaration)
                recordSession {
                    val attributes = linkedMapOf("${long}first" to "one", "${long}second" to "two") + (1..8).map { "key-$it" to "$it" }
                    eventBus.emit(StateUpdate.KEY, StateUpdate(declaration, "with-keys", false, clock.now(), attributes, 0))
                }
            },
            assertAction = {
                val event = checkNotNull(getSingleSessionEnvelope().changeLog().events).single {
                    it.name == AppStateKeys.CHANGE_LOG_EVENT_PREFIX + "keyed" && it.attributes.value(AppStateKeys.NEW_VALUE) == "with-keys"
                }
                val ownKeys = event.attributes.keys() - setOf(AppStateKeys.SEQ, AppStateKeys.NEW_VALUE, AppStateKeys.NEW_VALUE_TYPE)
                val cut = "k".repeat(997) + "..."
                assertEquals(setOf(cut) + (1..6).map { "key-$it" }, ownKeys)
                assertEquals("one", event.attributes.value(cut))
            },
        )
    }

    @Test
    fun `each change is published on the event bus where any handler can observe it`() {
        assumeRecordedState(otelSdkMode)
        val updates = CopyOnWriteArrayList<StateUpdate>()
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(10)
                    source.onStateChange("p", clock.now())
                    clock.tick(10)
                    simulateConnectivityChange(ConnectivityStatus.Wifi(true))
                    clock.tick(10)
                    source.onStateChange("q", clock.now())
                }
            },
            assertAction = {
                val tests = updates.filter { it.declaration.name == "test" }
                assertEquals(listOf("p", "q"), tests.map { it.value })
                assertEquals(listOf(false, false), tests.map { it.generated })
                assertTrue(tests[0].timeMs < tests[1].timeMs)
                assertEquals(listOf("wifi"), updates.filter { it.declaration.name == "network" }.map { it.value })
                assertEquals(100, tests.first().declaration.changeLimit)
            },
        )
    }

    @Test
    fun `no state span starts or stops at a part change and each part opens holding every state's value`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("one", clock.now()) }
                recordSession { source.onStateChange("two", clock.now()) }
                recordSession {}
            },
            assertAction = {
                val parts = getSessionEnvelopes(3)
                parts.forEach { part ->
                    val perStateSpans = (part.data.spans.orEmpty() + part.data.spanSnapshots.orEmpty())
                        .filter { it.name?.startsWith(AppStateKeys.CHANGE_LOG_EVENT_PREFIX) == true }
                    assertEquals(emptyList<String>(), perStateSpans.map { it.name })
                }
                val expectedOpening = listOf("UNKNOWN", "one", "two")
                parts.forEachIndexed { index, part ->
                    val opening = part.changeLog()
                    assertEquals(expectedOpening[index], opening.attr(AppStateKeys.INITIAL_VALUE + "test"))
                    assertEquals("unverified", opening.attr(AppStateKeys.INITIAL_VALUE + "network"))
                }
            },
            otelExportAssertion = {
                assertFalse(awaitSpans(0) { it.name.startsWith(AppStateKeys.CHANGE_LOG_EVENT_PREFIX) }.isNotEmpty())
            },
        )
    }

    @Test
    fun `an update emitted on the bus under a declaration the SDK never accepted changes nothing`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                recordSession {
                    embrace.logInfo("before stray updates")
                    val strayName = StateDeclaration("stray", 10, emptyList(), null)
                    val impostor = StateDeclaration("test", 100, emptyList(), null)
                    eventBus.emit(StateUpdate.KEY, StateUpdate(strayName, "x", false, clock.now(), emptyMap(), 0))
                    eventBus.emit(StateUpdate.KEY, StateUpdate(impostor, "forged", false, clock.now(), emptyMap(), 0))
                    embrace.logInfo("after stray updates")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.listedChanges()
                assertEquals(emptyList<String>(), listed.filter { it.name == "stray" || it.value == "forged" }.map { it.name })

                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                val before = logs.single { it.body == "before stray updates" }
                val after = logs.single { it.body == "after stray updates" }
                assertEquals(before.attr(AppStateKeys.PACKED), after.attr(AppStateKeys.PACKED))
                assertEquals(before.attr(AppStateKeys.SEQ), after.attr(AppStateKeys.SEQ))
                val stamped = unpack(checkNotNull(after.attr(AppStateKeys.PACKED)))
                assertNull(stamped["stray"])
                assertEquals("UNKNOWN", stamped["test"]?.first)
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
