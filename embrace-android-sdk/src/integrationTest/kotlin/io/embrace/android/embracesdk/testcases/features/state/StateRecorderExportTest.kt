package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.UnboundedTestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What an app's own OpenTelemetry processors and exporters are given when state is captured through the ordered recorder.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule()

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `association rendering exports per-state log attributes, span sequence numbers and one event per change`() {
        val seenByProcessor = CopyOnWriteArrayList<Map<String, Any>>()
        val logProcessor = FakeLogRecordProcessor { record -> seenByProcessor.add(HashMap(record.attributes)) }
        val sequenceAtStart = CopyOnWriteArrayList<Any?>()
        val spanProcessor = RecordingSpanProcessor(
            atStart = { if (it.name == "over-a-change") sequenceAtStart.add(it.attributes["emb.app.state.seq"]) },
        )
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addLogRecordProcessor(logProcessor)
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(spanProcessor)
                embrace.setResourceAttribute("emb.process_identifier", "set-by-the-app")
            },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    embrace.logInfo("after-a")
                    val span = checkNotNull(embrace.startSpan("over-a-change"))
                    setTestState("b")
                    span.stop()
                }
                recordSession { setTestState("c") }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val changeLogs = parts.map { it.changeLog() }
                val processIdentifier = checkNotNull(parts.first().findSessionPartSpan().attr("emb.process_identifier"))
                val embraceLog = checkNotNull(getSingleLogEnvelope().data.logs).single()

                // a log: the same values Embrace gets packed, here under a key for each state, with the number as a number
                val appLog = logExporter.exportedLogs.single { it.body == "after-a" }
                assertEquals(embraceLog.stateValues(), appLog.attributes.stateValues())
                assertEquals(embraceLog.stateSequence(), appLog.attributes["emb.app.state.seq"])
                assertNull(appLog.attributes["emb.app.state.packed"])
                assertNull(embraceLog.attr("emb.app.state.value.test"))
                val seen = seenByProcessor.single { it["emb.app.state.value.test"] != null && it["emb.type"] == "sys.log" }
                assertEquals("a", seen["emb.app.state.value.test"])

                // a span: the same two numbers as in Embrace's payload, as numbers, and no values
                val appSpan = spanExporter.exportedSpans.single { it.name == "over-a-change" }
                val embraceSpan = parts.first().findSpansByName("over-a-change").single()
                assertEquals(checkNotNull(embraceSpan.attr("emb.app.state.seq")).toLong(), appSpan.attributes["emb.app.state.seq"])
                val endSequence = checkNotNull(embraceSpan.attr("emb.app.state.end_seq")).toLong()
                assertEquals(endSequence, appSpan.attributes["emb.app.state.end_seq"])
                val startSequence = checkNotNull(embraceSpan.attr("emb.app.state.seq")).toLong()
                assertEquals(startSequence, appSpan.attributes["emb.app.state.seq"])

                // value captured inside the app processor's onStart
                assertEquals(listOf<Any?>(startSequence), sequenceAtStart.toList())

                // the change log itself is Embrace's alone
                assertTrue(spanExporter.exportedSpans.none { it.name == "emb-states" })
                assertTrue(spanExporter.exportedSpans.all { it.events.size <= 128 })

                // the events: one for each change the two change logs list, with the same numbers, values and times
                val changeEvents = logExporter.exportedLogs.filter { it.eventName == "emb.app.state.change" }
                val listed = changeLogs.flatMap { log ->
                    log.events.orEmpty().map { event ->
                        val attributes = checkNotNull(event.attributes).associate { it.key to it.data }
                        Triple(
                            checkNotNull(attributes["emb.app.state.seq"]).toLong(),
                            checkNotNull(event.name).removePrefix("emb-state-") to attributes["emb.app.state.new_value"],
                            event.timestampNanos,
                        )
                    }
                }
                assertEquals(
                    listed,
                    changeEvents.map {
                        Triple(
                            it.attributes["emb.app.state.seq"] as Long,
                            it.attributes["emb.app.state.name"] to it.attributes["emb.app.state.new_value"],
                            it.timestamp,
                        )
                    },
                )
                val toB = changeEvents.single { it.attributes["emb.app.state.new_value"] == "b" }
                assertEquals("a", toB.attributes["emb.app.state.previous_value"])
                assertEquals("state", toB.attributes["emb.type"])
                assertEquals("process", toB.attributes["emb.entity.type"])
                assertEquals(processIdentifier, toB.attributes["emb.entity.id"])
                assertTrue((toB.attributes["log.record.uid"] as String).isNotEmpty())
                assertEquals(SeverityNumber.INFO, toB.severityNumber)
                assertEquals("INFO", toB.severityText)
                assertNull(toB.body)
                assertFalse(toB.spanContext.isValid)
                assertTrue(checkNotNull(toB.observedTimestamp) >= checkNotNull(toB.timestamp))
                assertEquals(
                    setOf(
                        "emb.type", "log.record.uid", "emb.entity.type", "emb.entity.id", "emb.app.state.seq",
                        "emb.app.state.name", "emb.app.state.new_value", "emb.app.state.previous_value",
                    ),
                    toB.attributes.keys,
                )

                // a part that opens with values is announced with all of them, and the first part of all opened with them too
                val snapshots = logExporter.exportedLogs.filter { it.eventName == "emb.app.state.snapshot" }
                assertEquals(2, snapshots.size)
                snapshots.zip(changeLogs).forEach { (snapshot, changeLog) ->
                    val opensAt = checkNotNull(changeLog.attr("emb.app.state.initial_seq")).toLong()
                    assertEquals(opensAt, snapshot.attributes["emb.app.state.seq"])
                    assertEquals(changeLog.valuesAt(opensAt), snapshot.attributes.stateValues())
                    assertEquals(checkNotNull(changeLog.startTimeNanos), snapshot.timestamp)
                    assertNull(snapshot.attributes["emb.session_part_id"])
                }
                assertEquals("system", snapshots.first().attributes["emb.app.state.value_type.screen-automatic"])

                // none of the events is in what Embrace is sent, and the resource names the process whatever the app set
                assertTrue(checkNotNull(getSingleLogEnvelope().data.logs).none { it.attr("emb.type") == "state" })
                (logExporter.exportedLogs.map { it.resource } + spanExporter.exportedSpans.map { it.resource }).forEach {
                    assertEquals(processIdentifier, it.attributes["emb.process_identifier"])
                }
            },
        )
    }

    @Test
    fun `verbose rendering exposes state values on exported spans and events but not in the Embrace payload`() {
        val keptFromStart = CopyOnWriteArrayList<ReadWriteSpan>()
        val processor = RecordingSpanProcessor(atStart = { if (it.name == "over-a-change") keptFromStart.add(it) })
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose")),
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(processor)
            },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    embrace.logInfo("in-verbose")
                    val span = checkNotNull(embrace.startSpan("over-a-change"))

                    // reading the ReadWriteSpan captured in onStart, mid-span
                    assertEquals("a", keptFromStart.single().attributes["emb.app.state.value.test"])
                    assertNull(keptFromStart.single().attributes["emb.app.state.end_value.test"])
                    setTestState("b")
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()

                // the same captured object, read again after stop()
                val kept = keptFromStart.single().attributes
                assertEquals("a", kept["emb.app.state.value.test"])
                assertEquals("b", kept["emb.app.state.end_value.test"])
                assertNull(kept["emb.app.state.end_value.network"])
                val ended = processor.ended.single { it.name == "over-a-change" }.attributes
                assertEquals(kept["emb.app.state.value.network"], ended["emb.app.state.value.network"])
                assertEquals("b", ended["emb.app.state.end_value.test"])

                // toSpanData() on what the processor was handed has the same value attributes: at onEnd, and afterwards
                // on the object kept since onStart
                val copies = listOf(processor.endedCopies.single { it.name == "over-a-change" }, keptFromStart.single().toSpanData())
                copies.forEach { copy ->
                    assertEquals("a", copy.attributes["emb.app.state.value.test"])
                    assertEquals("b", copy.attributes["emb.app.state.end_value.test"])
                    assertEquals(kept["emb.app.state.seq"], copy.attributes["emb.app.state.seq"])
                }

                val exported = spanExporter.exportedSpans.single { it.name == "over-a-change" }.attributes
                assertEquals("a", exported["emb.app.state.value.test"])
                assertEquals("b", exported["emb.app.state.end_value.test"])
                val differing = exported.keys.filter { it.startsWith("emb.app.state.end_value.") }
                assertEquals(listOf("emb.app.state.end_value.test"), differing)
                assertEquals((exported["emb.app.state.seq"] as Long) + 1, exported["emb.app.state.end_seq"])

                // payload spans: seq attributes only, no value attributes
                val embraceSpan = part.findSpansByName("over-a-change").single()
                assertEquals(exported["emb.app.state.seq"].toString(), embraceSpan.attr("emb.app.state.seq"))
                val allKeys = part.data.spans.orEmpty().filter { it.name != "emb-states" }.flatMap { it.attributes.orEmpty() }
                    .mapNotNull { it.key }
                assertTrue(allKeys.none { it.startsWith("emb.app.state.value") || it.startsWith("emb.app.state.end_value") })

                // an exported log has the same per-state attributes as in the other rendering, and nothing packed
                val appLog = logExporter.exportedLogs.single { it.body == "in-verbose" }.attributes
                val embraceLog = checkNotNull(getSingleLogEnvelope().data.logs).single { it.body == "in-verbose" }
                assertEquals(embraceLog.stateValues(), appLog.stateValues())
                assertEquals(embraceLog.stateSequence(), appLog["emb.app.state.seq"])
                assertNull(appLog["emb.app.state.packed"])

                // a change event shows every state's value once the change is made
                val toB = logExporter.exportedLogs.single { it.attributes["emb.app.state.new_value"] == "b" }
                assertEquals("b", toB.attributes["emb.app.state.value.test"])
                assertEquals(part.changeLog().valuesAt(toB.attributes["emb.app.state.seq"] as Long), toB.attributes.stateValues())
            },
        )
    }

    @Test
    fun `a span stopped with a time before its start reads its end state at its start time`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose")),
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    setTestState("a")
                    clock.tick(10)
                    val beforeEitherStart = clock.now()
                    clock.tick(10)

                    // a change made after the span has started, in the millisecond it started in
                    val first = checkNotNull(embrace.startSpan("changed-in-its-first-millisecond"))
                    test.onStateChange("b", clock.now())
                    assertTrue(first.stop(endTimeMs = beforeEitherStart))

                    // a change made a millisecond after the span started
                    clock.tick(10)
                    val second = checkNotNull(embrace.startSpan("changed-a-millisecond-later"))
                    clock.tick(1)
                    test.onStateChange("c", clock.now())
                    assertTrue(second.stop(endTimeMs = beforeEitherStart))

                    // startTimeMs is ahead of the clock, and stop() takes its end time from the clock
                    clock.tick(10)
                    val third = checkNotNull(embrace.startSpan("starts-in-the-future", startTimeMs = clock.now() + 1_000))
                    test.onStateChange("d", clock.now())
                    assertTrue(third.stop())
                }
            },
            assertAction = {
                val first = spanExporter.exportedSpans.single { it.name == "changed-in-its-first-millisecond" }
                assertEquals(first.startTimestamp, first.endTimestamp)

                // read at the time passed to stop() the end would predate "b"
                assertEquals("a", first.attributes["emb.app.state.value.test"])
                assertEquals("b", first.attributes["emb.app.state.end_value.test"])
                assertEquals((first.attributes["emb.app.state.seq"] as Long) + 1, first.attributes["emb.app.state.end_seq"])

                // read at the time stop() was called the end would include "c"
                val second = spanExporter.exportedSpans.single { it.name == "changed-a-millisecond-later" }
                assertEquals(second.startTimestamp, second.endTimestamp)
                assertEquals("b", second.attributes["emb.app.state.value.test"])
                assertTrue(second.attributes.keys.none { it.startsWith("emb.app.state.end_") })
                val embraceSpan = getSingleSessionEnvelope().findSpansByName("changed-a-millisecond-later").single()
                assertNull(embraceSpan.attr("emb.app.state.end_seq"))

                // the end is clamped to the start here too. Either time reads the newest values, so this cannot tell them apart
                val third = spanExporter.exportedSpans.single { it.name == "starts-in-the-future" }
                assertEquals(third.startTimestamp, third.endTimestamp)
                assertEquals("c", third.attributes["emb.app.state.value.test"])
                assertEquals("d", third.attributes["emb.app.state.end_value.test"])
            },
        )
    }

    @Test
    fun `app writes to reserved state keys are dropped from spans and from logs`() {
        val writers = listOf<Pair<String, ReadWriteSpan.(String) -> Unit>>(
            "string" to { setStringAttribute(it, "x") },
            "long" to { setLongAttribute(it, 1L) },
            "double" to { setDoubleAttribute(it, 1.0) },
            "boolean" to { setBooleanAttribute(it, true) },
            "strings" to { setStringListAttribute(it, listOf("x")) },
            "longs" to { setLongListAttribute(it, listOf(1L)) },
            "doubles" to { setDoubleListAttribute(it, listOf(1.0)) },
            "booleans" to { setBooleanListAttribute(it, listOf(true)) },
            "bytes" to { setByteArrayAttribute(it, byteArrayOf(1)) },
            "any" to { setAnyValueAttribute(it, AnyValue.StringValue("x")) },
        )
        val write: (ReadWriteSpan) -> Unit = { span ->
            writers.forEach { (kind, set) ->
                span.set("emb.app.state.forged-$kind")
                span.set("app.own-$kind")
            }
            span.setLongAttribute("emb.app.state.seq", 123_456L)
            span.setStringAttribute("emb.app.state.end_seq", "forged")
            span.setStringAttribute("emb.app.state.value.test", "forged")
            span.addEvent("app-event", 0L) { setStringAttribute("emb.app.state.on-an-event", "kept") }
        }
        val processor = RecordingSpanProcessor(atStart = write, atEnding = write)
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = {
                embrace.addSpanProcessor(processor)
                embrace.addSpanExporter(spanExporter)
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    val span = checkNotNull(embrace.startSpan("written-to"))
                    assertFalse(span.addAttribute("emb.app.state.seq", "999"))
                    assertFalse(span.addAttribute("emb.app.state.mine", "x"))
                    assertTrue(span.addAttribute("emb.state.mine", "still allowed"))
                    span.stop()
                    embrace.logMessage(
                        "with-forged-attributes",
                        io.embrace.android.embracesdk.Severity.INFO,
                        mapOf("emb.app.state.packed" to "forged", "emb.app.state.seq" to "999", "emb.app.state.mine" to "x"),
                    )
                }
            },
            assertAction = {
                val embraceSpan = getSingleSessionEnvelope().findSpansByName("written-to").single()
                val exported = spanExporter.exportedSpans.single { it.name == "written-to" }.attributes
                listOf(exported.keys, embraceSpan.attributes.orEmpty().mapNotNull { it.key }).forEach { keys ->
                    assertEquals(setOf("emb.app.state.seq"), keys.filter { it.startsWith(STATE_STEM) }.toSet())
                    writers.forEach { (kind, _) -> assertTrue("app.own-$kind" in keys) }
                }
                assertEquals(embraceSpan.attr("emb.app.state.seq"), exported["emb.app.state.seq"].toString())
                assertTrue((exported["emb.app.state.seq"] as Long) < 123_456L)
                assertEquals("still allowed", embraceSpan.attr("emb.state.mine"))

                // the stem is only reserved on the span's own attributes
                val event = spanExporter.exportedSpans.single { it.name == "written-to" }.events.first { it.name == "app-event" }
                assertEquals("kept", event.attributes["emb.app.state.on-an-event"])

                // log: forged keys absent from the payload copy; on the exported record they are gone or hold the SDK's value
                val embraceLog = checkNotNull(getSingleLogEnvelope().data.logs).single()
                assertEquals("a", embraceLog.stateValues()["test"])
                assertTrue(embraceLog.stateSequence() in 1..998)
                assertNull(embraceLog.attr("emb.app.state.mine"))
                val appLog = logExporter.exportedLogs.single { it.body == "with-forged-attributes" }.attributes
                assertEquals(embraceLog.stateSequence(), appLog["emb.app.state.seq"])
                assertFalse("emb.app.state.packed" in appLog)
                assertFalse("emb.app.state.mine" in appLog)
                assertEquals("a", appLog["emb.app.state.value.test"])
            },
        )
    }

    @Test
    fun `a change event gets a generated record id even when the change has an attribute under that key`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange(
                        newState = "with-a-record-id",
                        transitionTimeMs = clock.now(),
                        transitionAttributes = mapOf("log.record.uid" to "set-by-the-state", "test.kept" to "1"),
                    )
                }
            },
            assertAction = {
                val event = logExporter.exportedLogs.single { it.attributes["emb.app.state.new_value"] == "with-a-record-id" }
                assertEquals("1", event.attributes["test.kept"])
                val recordId = event.attributes["log.record.uid"] as String
                assertTrue(recordId.isNotEmpty())
                assertFalse(recordId == "set-by-the-state")

                // the span event in Embrace's payload is not a log record, so there the attribute is just the state's
                val listed = getSingleSessionEnvelope().changeLog().eventsOf("test")
                    .single { it["emb.app.state.new_value"] == "with-a-record-id" }
                assertEquals("set-by-the-state", listed["log.record.uid"])
            },
        )
    }

    @Test
    fun `records emitted through the OTel API are stamped, and one that reuses a state event's name and type is delivered`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    setTestState("a")
                    logger.emit(body = "from-the-api")
                    logger.emit(body = "looks-like-a-state-event", eventName = "emb.app.state.change") {
                        setStringAttribute("emb.type", "state")
                    }
                }
            },
            assertAction = {
                val delivered = checkNotNull(getSingleLogEnvelope().data.logs)
                val plain = delivered.single { it.body == "from-the-api" }
                assertEquals("a", plain.stateValues()["test"])
                assertNull(plain.attr("emb.observed_time_unix_nano"))

                // only the SDK's own state events are kept from Embrace, and those are recognised by how they were emitted
                val lookalike = delivered.single { it.body == "looks-like-a-state-event" }
                assertEquals("a", lookalike.stateValues()["test"])
                val exported = logExporter.exportedLogs.single { it.body == "looks-like-a-state-event" }
                assertEquals("a", exported.attributes["emb.app.state.value.test"])
            },
        )
    }

    @Test
    fun `OTel API logs typed as native crash or exit get the same packed state as an untyped log`() {
        val types = listOf(EmbType.System.NativeCrash.value, EmbType.System.Exit.value)
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    setTestState("a")
                    logger.emit(body = "untyped")
                    types.forEach { type ->
                        logger.emit(body = "typed-$type") { setStringAttribute("emb.type", type) }
                    }
                }
            },
            assertAction = {
                val delivered = checkNotNull(getSingleLogEnvelope().data.logs)
                val untyped = delivered.single { it.body == "untyped" }
                assertEquals("a", untyped.stateValues()["test"])
                val exportedUntyped = logExporter.exportedLogs.single { it.body == "untyped" }.attributes.stateValues()

                types.forEach { type ->
                    val copy = delivered.single { it.body == "typed-$type" }
                    assertEquals(type, copy.attr("emb.type"))
                    assertEquals(untyped.attr("emb.app.state.packed"), copy.attr("emb.app.state.packed"))
                    assertEquals(untyped.stateSequence(), copy.stateSequence())

                    val exported = logExporter.exportedLogs.single { it.body == "typed-$type" }.attributes
                    assertEquals(exportedUntyped, exported.stateValues())
                    assertEquals(untyped.stateSequence(), exported["emb.app.state.seq"])
                }
            },
        )
    }

    @Test
    fun `while the persistence executor is blocked logs and spans already have the new value and no change event exists yet`() {
        val changeEvents = CopyOnWriteArrayList<Any?>()
        val logProcessor = FakeLogRecordProcessor { record ->
            if (record.eventName == "emb.app.state.change" && record.attributes["emb.app.state.name"] == "test") {
                changeEvents.add(record.attributes["emb.app.state.new_value"])
            }
        }
        var eventsBeforeWrite: List<Any?> = emptyList()
        var journalSequenceBeforeWrite = -1L
        var journalBytesBeforeWrite = -1L
        var journalBytesWhileHeld = -2L
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addLogRecordProcessor(logProcessor) },
            testCaseAction = {
                recordSession {
                    val writer = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    setTestState("written")
                    writer.blockingMode = true
                    val journal = journalFile(partDirsOnDisk().last())
                    journalBytesBeforeWrite = journal.length()

                    // reported on this thread with the worker that writes held: nothing touches the file
                    setTestState("held-back")
                    embrace.logInfo("while-held")
                    checkNotNull(embrace.startSpan("while-held")).stop()
                    journalBytesWhileHeld = journal.length()
                    val onDisk = journalOnDisk(checkNotNull(journal.parentFile)) as ReadStateJournal.Contents
                    journalSequenceBeforeWrite = onDisk.highestSequence
                    eventsBeforeWrite = changeEvents.toList()
                    writer.blockingMode = false
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val log = checkNotNull(getSingleLogEnvelope().data.logs).single()
                assertEquals("held-back", log.stateValues()["test"])
                assertEquals(log.stateSequence().toString(), part.findSpansByName("while-held").single().attr("emb.app.state.seq"))
                assertEquals(journalBytesBeforeWrite, journalBytesWhileHeld)
                assertEquals(log.stateSequence() - 1, journalSequenceBeforeWrite)

                // the event for the written change had gone out, and the one for the held change only followed its write
                assertEquals(listOf<Any?>("written"), eventsBeforeWrite)
                assertEquals(listOf<Any?>("written", "held-back"), changeEvents.take(2))
                assertEquals("held-back", part.changeLog().valuesAt(log.stateSequence())["test"])
            },
        )
    }

    @Test
    fun `the 1001st queued change event is dropped and counted while emb-states keeps the change`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    val events = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker)
                    events.blockingMode = true
                    val source = findDataSource<UnboundedTestStateDataSource>()
                    repeat(1_007) { source.onStateChange("v$it", clock.now()) }
                    events.blockingMode = false
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals("7", part.limitCount("state_change_event"))
                assertEquals(1_007, part.changeLog().eventsOf("test-unbounded").size)
                assertNull(part.changeLog().attr("emb.app.state.dropped_changes"))
                val delivered = logExporter.exportedLogs
                    .filter { it.eventName == "emb.app.state.change" && it.attributes["emb.app.state.name"] == "test-unbounded" }
                    .map { it.attributes["emb.app.state.new_value"] }
                assertEquals((0 until 1_000).map { "v$it" }, delivered)
            },
        )
    }

    private fun EmbraceActionInterface.setTestState(value: String) {
        clock.tick(1)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    private fun Map<String, Any>.stateValues(): Map<String, String> = filterKeys { it.startsWith("emb.app.state.value.") }
        .map { it.key.removePrefix("emb.app.state.value.") to it.value.toString() }
        .toMap()

    /**
     * A span processor of the app's that records what it is handed and can write to it as a span starts and as it is ending.
     */
    private class RecordingSpanProcessor(
        private val atStart: (ReadWriteSpan) -> Unit = {},
        private val atEnding: (ReadWriteSpan) -> Unit = {},
    ) : SpanProcessor {
        val ended = CopyOnWriteArrayList<ReadableSpan>()
        val endedCopies = CopyOnWriteArrayList<SpanData>()

        override fun onStart(span: ReadWriteSpan, parentContext: Context) = atStart(span)
        override fun onEnding(span: ReadWriteSpan) = atEnding(span)
        override fun onEnd(span: ReadableSpan) {
            ended.add(span)
            endedCopies.add(span.toSpanData())
        }

        override fun isStartRequired(): Boolean = true
        override fun isEndRequired(): Boolean = true
        override fun isOnEndingRequired(): Boolean = true
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }
}

/**
 * What an app gets when the only receiver registered is a span exporter.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderSpanOnlyExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule(ownExporters = SdkIntegrationTestRule.OwnExporters.NONE)

    private val spanExporter = FakeSpanExporter()

    @Test
    fun `with only a span exporter the default rendering puts state values on spans and emits no events`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    checkNotNull(embrace.startSpan("a-span")).stop()
                    embrace.logInfo("a-log")
                }
            },
            assertAction = {
                assertEquals("a", spanExporter.exportedSpans.single { it.name == "a-span" }.attributes["emb.app.state.value.test"])
                val events = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker)
                assertEquals(0, events.submitCount)
                assertEquals("a", checkNotNull(getSingleLogEnvelope().data.logs).single().stateValues()["test"])
                assertNull(getSingleSessionEnvelope().limitCount("state_change_event"))
            },
        )
    }

    private fun EmbraceActionInterface.setTestState(value: String) {
        clock.tick(1)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }
}
