package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.KeyedStateDataSource
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.instrumented.schema.AppStateRendering
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * What an app's own OpenTelemetry processors and exporters are handed of app state with the newer state model on, observed
 * through the whole SDK.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR, ::stateV2Setup)

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `with a log exporter the app sees per-state attributes on logs, sequence numbers on spans and an event per listed change`() {
        var partStartMs = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                partStartMs = recordSession {
                    reportTestState("a")
                    val span = embrace.startSpan("across")
                    clock.tick(5)
                    reportTestState(MadeUpValue("made-up"))
                    span?.stop()
                    embrace.logMessage("hello", Severity.INFO)
                }.startTimeMs
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val payloadLogs = getSingleLogEnvelope().getLogs { true }

                // logs: per-state attributes, a numeric sequence attribute, and no packed attribute
                val exported = logExporter.exportedLogs.single { it.body == "hello" }
                val inPayload = payloadLogs.single { it.body == "hello" }
                val packed = unpackStates(checkNotNull(inPayload.attr(PACKED)))
                assertEquals(packed.mapValues { it.value.removePrefix("~") }, exported.stateValues())
                assertEquals("system", exported.attributes["emb.app.state.value_type.test"])
                assertNull(exported.attributes["emb.app.state.value_type.network"])
                assertEquals(checkNotNull(inPayload.attr(SEQ)).toLong(), exported.attributes[SEQ])
                assertFalse(exported.attributes.containsKey(PACKED))
                assertTrue(inPayload.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.value") == true })

                // on a span: the same two numbers as in the payload, as whole numbers, and no values
                val exportedSpan = spanExporter.exportedSpans.single { it.name == "across" }
                val payloadSpan = checkNotNull(part.data.spans).single { it.name == "across" }
                assertEquals(checkNotNull(payloadSpan.attr(SEQ)).toLong(), exportedSpan.attributes[SEQ])
                assertEquals(checkNotNull(payloadSpan.attr(END_SEQ)).toLong(), exportedSpan.attributes[END_SEQ])
                assertTrue(exportedSpan.carriesNoValues())

                // the span that lists the part's changes goes to no exporter
                assertTrue(spanExporter.exportedSpans.none { it.name == "emb-states" })

                // a change event for each change the part's change log lists, with the same number, in the same order
                val changes = logExporter.exportedLogs.filter { it.eventName == CHANGE_EVENT }
                val listed = checkNotNull(changeLog.events)
                assertEquals(listed.map { it.sequence() }, changes.map { it.attributes[SEQ] })
                assertEquals(listed.map { it.stateName() }, changes.map { it.attributes["emb.app.state.name"] })
                assertEquals(listed.map { it.attr(NEW_VALUE) }, changes.map { it.attributes[NEW_VALUE] })
                assertEquals(listed.map { it.timestampNanos }, changes.map { it.timestamp })

                val madeUp = changes.single { it.attributes[NEW_VALUE] == "made-up" }
                assertEquals("a", madeUp.attributes["emb.app.state.previous_value"])
                assertEquals("system", madeUp.attributes["emb.app.state.new_value_type"])
                assertNull(madeUp.attributes["emb.app.state.previous_value_type"])
                assertEquals("state", madeUp.attributes["emb.type"])
                assertEquals("process", madeUp.attributes["emb.entity.type"])
                assertEquals(checkNotNull(payloadSpan.attr("emb.process_identifier")), madeUp.attributes["emb.entity.id"])
                assertNotNull(madeUp.attributes["log.record.uid"])
                assertEquals(SeverityNumber.INFO, madeUp.severityNumber)
                assertEquals("INFO", madeUp.severityText)
                assertNull(madeUp.body)
                assertNotNull(madeUp.observedTimestamp)
                assertFalse(madeUp.spanContext.isValid)
                // an event carries the change alone: no session ids, and none of what every other log is stamped with
                val allowed = setOf(
                    "emb.type", SEQ, "emb.entity.type", "emb.entity.id", "emb.app.state.name", NEW_VALUE,
                    "emb.app.state.new_value_type", "emb.app.state.previous_value", "emb.app.state.previous_value_type",
                    "log.record.uid",
                )
                changes.forEach { assertEquals(emptySet<String>(), it.attributes.keys - allowed) }

                // a part that opens with values is announced by one event that gives every state's value
                val snapshot = logExporter.exportedLogs.single { it.eventName == SNAPSHOT_EVENT }
                assertEquals(checkNotNull(changeLog.attr("emb.app.state.initial_seq")).toLong(), snapshot.attributes[SEQ])
                assertEquals(changeLog.valuesAt(0), snapshot.stateValues())
                assertEquals("system", snapshot.attributes["emb.app.state.value_type.screen-automatic"])
                assertEquals(partStartMs, checkNotNull(snapshot.timestamp).nanosToMillis())
                assertTrue(logExporter.exportedLogs.indexOf(snapshot) < logExporter.exportedLogs.indexOf(changes.first()))

                // none of these events reaches the payload, and what ties them to the process is in the resource
                assertEquals(listOf("hello"), payloadLogs.map { it.body })
                assertEquals(payloadSpan.attr("emb.process_identifier"), madeUp.resource.attributes["emb.process_identifier"])
            },
        )
    }

    @Test
    fun `with span receivers only the app's spans show all values while no events are produced and the payload stays lean`() {
        val seenAtStart = Collections.synchronizedMap(HashMap<String, Map<String, Any>>())
        val seenAtEnd = Collections.synchronizedMap(HashMap<String, Map<String, Any>>())
        val processor = FakeSpanProcessor(
            onStartAction = { span ->
                seenAtStart[span.name] = span.attributes.toMap()
                // what a processor copies back under the reserved stem is refused, while its other writes reach the real span
                span.setStringAttribute("emb.app.state.value.test", "forged")
                span.setStringAttribute("set-by-processor", "kept")
            },
            onEndAction = { span -> seenAtEnd[span.name] = span.attributes.toMap() },
        )
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(processor)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    val changed = embrace.startSpan("changed")
                    val unchanged = embrace.startSpan("unchanged")
                    unchanged?.stop()
                    clock.tick(5)
                    reportTestState(MadeUpValue("made-up"))
                    changed?.stop()
                    embrace.logMessage("hello", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()

                val changed = spanExporter.exportedSpans.single { it.name == "changed" }
                val startNumber = changed.attributes[SEQ] as Long
                assertEquals(changeLog.valuesAt(startNumber), changed.values("emb.app.state.value."))
                assertEquals("a", changed.attributes["emb.app.state.value.test"])
                // at its end, only what differed from its start
                assertEquals(mapOf("test" to "made-up"), changed.values("emb.app.state.end_value."))
                assertEquals("system", changed.attributes["emb.app.state.end_value_type.test"])
                assertEquals(changeLog.changeNumber("test", "made-up"), changed.attributes[END_SEQ])

                val unchanged = spanExporter.exportedSpans.single { it.name == "unchanged" }
                assertEquals(changeLog.valuesAt(startNumber), unchanged.values("emb.app.state.value."))
                assertTrue(unchanged.values("emb.app.state.end_value.").isEmpty())
                assertNull(unchanged.attributes[END_SEQ])

                // a processor is handed the same values, from the span's start on
                assertEquals("a", seenAtStart.getValue("changed")["emb.app.state.value.test"])
                assertEquals(startNumber, seenAtStart.getValue("changed")[SEQ])
                assertEquals("made-up", seenAtEnd.getValue("changed")["emb.app.state.end_value.test"])
                assertEquals("kept", seenAtEnd.getValue("changed")["set-by-processor"])

                // the payload has the two numbers and never a value, and the forged attribute is nowhere
                val inPayload = checkNotNull(part.data.spans).single { it.name == "changed" }
                assertEquals(setOf(SEQ, END_SEQ), inPayload.stateAttributes().keys)
                assertEquals("kept", inPayload.attr("set-by-processor"))
                assertEquals("a", changed.attributes["emb.app.state.value.test"])

                // with nothing that receives logs, the SDK does not set up the making of events at all
                assertFalse(testRule.services.otelSdkConfig.stateEventsWanted)
                val log = getSingleLogEnvelope().getLogs { it.body == "hello" }.single()
                assertNotNull(log.attr(PACKED))
            },
        )
    }

    @Test
    fun `a span object a processor kept from the start callback still shows start and end values long after the end`() {
        val kept = ConcurrentHashMap<String, ReadWriteSpan>()
        var whileEnding: () -> Unit = {}
        val processor = FakeSpanProcessor(
            onStartAction = { span -> kept[span.name] = span },
            onEndAction = { span ->
                if (span.name == "kept, busy end") {
                    whileEnding()
                }
            },
        )
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = { embrace.addSpanProcessor(processor) },
            testCaseAction = {
                recordSession {
                    // one span is dated ahead of every state value, so it has nothing to show for its start
                    val early = embrace.createSpan("kept, early")
                    early?.start(clock.now() - BEFORE_ANY_VALUE_MS)
                    reportTestState("a")
                    val span = embrace.startSpan("kept")
                    clock.tick(5)
                    reportTestState("b")
                    span?.stop()
                    early?.stop()

                    // far more changes afterwards than the SDK keeps sets of recent values
                    val keyed = findDataSource<KeyedStateDataSource>()
                    repeat(MANY_CHANGES) { keyed.onStateChange("k$it", clock.now()) }

                    // and for one more span that many changes happen inside the app's own end callback, which never looks
                    val busy = embrace.startSpan("kept, busy end")
                    reportTestState("c")
                    whileEnding = { repeat(MANY_CHANGES) { keyed.onStateChange("e$it", clock.now()) } }
                    busy?.stop()

                    // a last one is never ended at all
                    embrace.startSpan("kept, never ended")
                    repeat(MANY_CHANGES) { keyed.onStateChange("n$it", clock.now()) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val shown = kept.getValue("kept").attributes
                assertEquals(changeLog.changeNumber("test", "a"), shown[SEQ])
                assertEquals(changeLog.changeNumber("test", "b"), shown[END_SEQ])
                assertEquals("a", shown["emb.app.state.value.test"])
                assertEquals("b", shown["emb.app.state.end_value.test"])
                // the snapshot of it agrees with the live view
                assertEquals("b", kept.getValue("kept").toSpanData().attributes["emb.app.state.end_value.test"])

                // with an end number alone, the values that go with that number are there all the same
                val early = kept.getValue("kept, early").attributes
                assertNull(early[SEQ])
                assertEquals(changeLog.changeNumber("test", "b"), early[END_SEQ])
                assertEquals("b", early["emb.app.state.end_value.test"])
                assertTrue(early.keys.none { it.startsWith("emb.app.state.value.") })

                val busy = kept.getValue("kept, busy end").attributes
                assertEquals(changeLog.changeNumber("test", "c"), busy[END_SEQ])
                assertEquals("b", busy["emb.app.state.value.test"])
                assertEquals("c", busy["emb.app.state.end_value.test"])

                // start values remain readable on the kept object even though this span has no end
                val running = kept.getValue("kept, never ended").attributes
                assertEquals("c", running["emb.app.state.value.test"])
                assertNull(running[END_SEQ])
                assertTrue(running.keys.none { it.startsWith("emb.app.state.end_value.") })
            },
        )
    }

    @Test
    fun `with a thousand events already queued further changes get no event and each one is tallied`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    val keyed = findDataSource<KeyedStateDataSource>()
                    // while nothing is written to the device every event waits for its entry
                    val worker = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    worker.blockingMode = true
                    repeat(QUEUE_CAPACITY + OVERFLOW) { keyed.onStateChange("k$it", clock.now()) }
                    worker.blockingMode = false
                    worker.runCurrentlyBlocked()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val name = KeyedStateDataSource.STATE_NAME

                // the list kept for Embrace is whole, whatever became of the events
                val listed = checkNotNull(part.changeLog().events).filter { it.stateName() == name }.map { it.attr(NEW_VALUE) }
                assertEquals(List(QUEUE_CAPACITY + OVERFLOW) { "k$it" }, listed)

                // events reached the app only for the changes that fitted in the queue
                val events = logExporter.exportedLogs
                    .filter { it.eventName == CHANGE_EVENT && it.attributes["emb.app.state.name"] == name }
                    .map { it.attributes[NEW_VALUE] }
                assertEquals(List(QUEUE_CAPACITY) { "k$it" }, events)
                val tallied = checkNotNull(part.getSessionPartSpan()).attr("emb.private.applied_limit.state_change_event.drop")
                assertEquals(OVERFLOW.toString(), tallied)
            },
        )
    }

    @Test
    fun `a span processor cannot write under the reserved prefix through any setter`() {
        assertProcessorCannotWriteUnderReservedPrefix(AppStateRendering.ASSOCIATION)
    }

    @Test
    fun `span events and span links may carry keys under the reserved prefix`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    val other = checkNotNull(embrace.startSpan("other"))
                    val span = checkNotNull(embrace.startSpan("target"))
                    assertFalse(span.addAttribute("emb.app.state.value.test", "on the span"))
                    assertTrue(span.addEvent("an event", null, mapOf("emb.app.state.value.test" to "on an event")))
                    assertTrue(span.addLink(other, mapOf("emb.app.state.value.test" to "on a link")))
                    span.stop()
                    other.stop()
                }
            },
            assertAction = {
                val inPayload = getSingleSessionEnvelope().data.spans.orEmpty().single { it.name == "target" }
                assertNull(inPayload.attr("emb.app.state.value.test"))
                val event = inPayload.events.orEmpty().single { it.name == "an event" }
                assertEquals("on an event", event.attr("emb.app.state.value.test"))
                val onLinks = inPayload.links.orEmpty()
                    .flatMap { it.attributes.orEmpty() }
                    .filter { it.key == "emb.app.state.value.test" }
                    .map { it.data }
                assertEquals(listOf("on a link"), onLinks)
            },
        )
    }

    @Test
    fun `a private log gets the packed values in the payload and is withheld from the app's exporter`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    testRule.services.otelSdkWrapper.sdkLogger.emit(body = "for Embrace alone") {
                        setStringAttribute("emb.private", "true")
                    }
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogs { it.body == "for Embrace alone" }.single()
                assertEquals("a", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
                assertNotNull(log.attr(SEQ))
                assertTrue(logExporter.exportedLogs.none { it.body == "for Embrace alone" })
            },
        )
    }

    @Test
    fun `an app cannot replace the process identifier on the resource and events point at the real one`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.setResourceAttribute("emb.process_identifier", "set by the app")
                embrace.setResourceAttribute("mine", "kept")
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                }
            },
            assertAction = {
                val processIdentifier = checkNotNull(checkNotNull(getSingleSessionEnvelope().getSessionPartSpan()).attr("emb.process_identifier"))
                val change = logExporter.exportedLogs.first { it.eventName == CHANGE_EVENT }
                assertEquals(processIdentifier, change.resource.attributes["emb.process_identifier"])
                assertEquals(processIdentifier, change.attributes["emb.entity.id"])
                assertEquals("kept", change.resource.attributes["mine"])

                // an event is tied to the rest by those two, and carries nothing that names a session
                val sessionKeys = listOf("emb.session_part_id", "emb.user_session_id", "session.id", PACKED)
                logExporter.exportedLogs
                    .filter { it.eventName == CHANGE_EVENT || it.eventName == SNAPSHOT_EVENT }
                    .forEach { event -> assertTrue(event.attributes.keys.toString(), sessionKeys.none(event.attributes::containsKey)) }
            },
        )
    }

    @Test
    fun `a long list of changes reaches an app as log records and never as one span`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val span = embrace.startSpan("across")
                    val keyed = findDataSource<KeyedStateDataSource>()
                    repeat(MANY_CHANGES) { keyed.onStateChange("k$it", clock.now()) }
                    span?.stop()
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertTrue(checkNotNull(changeLog.events).size > MANY_CHANGES)

                // no span the app's exporter gets holds them, and none comes near the number of events a span may hold
                assertTrue(spanExporter.exportedSpans.isNotEmpty())
                assertTrue(spanExporter.exportedSpans.none { it.name == "emb-states" })
                assertTrue(spanExporter.exportedSpans.all { it.events.size < MOST_EVENTS_ON_A_SPAN })
                val events = logExporter.exportedLogs.filter {
                    it.eventName == CHANGE_EVENT && it.attributes["emb.app.state.name"] == KeyedStateDataSource.STATE_NAME
                }
                assertEquals(List(MANY_CHANGES) { "k$it" }, events.map { it.attributes[NEW_VALUE] })
            },
        )
    }

    @Test
    fun `the rendering an app sets in its config is the one it gets`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = AppStateRendering.VERBOSE),
            ),
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val span = embrace.startSpan("across")
                    reportTestState("a")
                    span?.stop()
                    embrace.logMessage("after a", Severity.INFO)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                // a log carries each state's value in this rendering as in the other
                val log = logExporter.exportedLogs.single { it.body == "after a" }
                assertEquals(changeLog.valuesAt(log.attributes[SEQ] as Long), log.stateValues())
                assertFalse(log.attributes.containsKey(PACKED))

                // detailed rendering with a log exporter: change events and spans both inline the values
                val change = logExporter.exportedLogs.single { it.eventName == CHANGE_EVENT && it.attributes[NEW_VALUE] == "a" }
                assertEquals(changeLog.valuesAt(change.attributes[SEQ] as Long), change.stateValues())
                val span = spanExporter.exportedSpans.single { it.name == "across" }
                assertEquals("UNKNOWN", span.attributes["emb.app.state.value.test"])
                assertEquals("a", span.attributes["emb.app.state.end_value.test"])
            },
        )
    }

    @Test
    fun `asking for sequence numbers alone works even when only a span exporter is registered`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = AppStateRendering.ASSOCIATION),
            ),
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    val span = embrace.startSpan("across")
                    reportTestState("a")
                    span?.stop()
                }
            },
            assertAction = {
                getSingleSessionEnvelope()
                val span = spanExporter.exportedSpans.single { it.name == "across" }
                assertNotNull(span.attributes[SEQ])
                assertNotNull(span.attributes[END_SEQ])
                assertTrue(span.carriesNoValues())
            },
        )
    }

    @Test
    fun `limit-rejected changes and changes between parts produce no event`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    repeat(103) { reportTestState("v$it") }
                }
                reportTestState("between")
                embrace.logMessage("between parts", Severity.INFO)
                recordSession { }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.changeLog() }
                val events = logExporter.exportedLogs.filter {
                    it.eventName == CHANGE_EVENT && it.attributes["emb.app.state.name"] == "test"
                }
                assertEquals((0 until 100).map { "v$it" }, events.map { it.attributes[NEW_VALUE] })
                val listed = checkNotNull(first.events).filter { it.stateName() == "test" }.map { it.sequence() }
                assertEquals(listed, events.map { it.attributes[SEQ] })

                // the resulting value still shows up on later logs and in the opening event of the following part
                val log = logExporter.exportedLogs.single { it.body == "between parts" }
                assertEquals("between", log.attributes["emb.app.state.value.test"])
                val snapshots = logExporter.exportedLogs.filter { it.eventName == SNAPSHOT_EVENT }
                assertEquals(2, snapshots.size)
                assertEquals("between", snapshots.last().attributes["emb.app.state.value.test"])
                assertEquals(checkNotNull(second.attr("emb.app.state.initial_seq")).toLong(), snapshots.last().attributes[SEQ])
            },
        )
    }

    @Test
    fun `app-set attributes under the reserved prefix are discarded for logs and spans`() {
        var refused: Boolean? = null
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("real")
                    embrace.logMessage(
                        "spoofed",
                        Severity.INFO,
                        mapOf("emb.app.state.value.test" to "forged", "emb.app.state.custom" to "forged", "kept" to "yes"),
                    )
                    val span = embrace.startSpan("spoofed")
                    refused = span?.addAttribute("emb.app.state.seq", "999") == false &&
                        span.addAttribute("emb.app.state.value.test", "forged") == false
                    span?.addAttribute("kept", "yes")
                    span?.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val inPayload = getSingleLogEnvelope().getLogs { it.body == "spoofed" }.single()
                val reservedKeys = inPayload.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith("emb.app.state.") }
                assertEquals(setOf(PACKED, SEQ), reservedKeys.toSet())
                assertEquals("yes", inPayload.attr("kept"))
                assertEquals("real", unpackStates(checkNotNull(inPayload.attr(PACKED)))["test"])

                val exported = logExporter.exportedLogs.single { it.body == "spoofed" }
                assertEquals("real", exported.attributes["emb.app.state.value.test"])
                assertEquals("", exported.attributes["emb.app.state.custom"])
                assertEquals("yes", exported.attributes["kept"])

                assertEquals(true, refused)
                val span = checkNotNull(part.data.spans).single { it.name == "spoofed" }
                assertEquals(part.changeLog().changeNumber("test", "real").toString(), span.attr(SEQ))
                assertEquals(setOf(SEQ), span.stateAttributes().keys)
                assertEquals("yes", span.attr("kept"))
            },
        )
    }

    @Test
    fun `a change shows on telemetry while its write is held back and its event waits for the write`() {
        val persistence = Worker.Background.SessionPersistenceWorker
        var eventsWhileHeld = -1
        var logWhileHeld: LogRecordData? = null
        var eventsOnceWritten = -1
        var partEndedWhenEventArrived = true
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val worker = testRule.setup.getFakedWorkerExecutor(persistence)
                    worker.blockingMode = true
                    reportTestState("held")
                    embrace.logMessage("while held", Severity.INFO)
                    embrace.startSpan("while held")?.stop()
                    testRule.drainExternalExports()
                    eventsWhileHeld = changeEvents("held")
                    logWhileHeld = logExporter.exportedLogs.single { it.body == "while held" }

                    worker.blockingMode = false
                    worker.runCurrentlyBlocked()
                    testRule.drainExternalExports()
                    eventsOnceWritten = changeEvents("held")
                    partEndedWhenEventArrived = false
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val number = part.changeLog().changeNumber("test", "held")
                assertEquals("held", checkNotNull(logWhileHeld).attributes["emb.app.state.value.test"])
                assertEquals(number, checkNotNull(logWhileHeld).attributes[SEQ])
                assertEquals(number, spanExporter.exportedSpans.single { it.name == "while held" }.attributes[SEQ])
                assertEquals(0, eventsWhileHeld)
                // the event leaves once its change is on the device, while the part is still in progress
                assertEquals(1, eventsOnceWritten)
                assertFalse(partEndedWhenEventArrived)
            },
        )
    }

    @Test
    fun `without an app id the newer state model stays off for an exporter-only app`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            expectSdkToStart = true,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logMessage("hello", Severity.INFO)
                    embrace.startSpan("span")?.stop()
                }
            },
            otelExportAssertion = {
                // no app id means no remote config fetch, so the rollout flag keeps its default (disabled)
                val log = logExporter.exportedLogs.single { it.body == "hello" }
                assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })
                assertTrue(logExporter.exportedLogs.none { it.eventName == CHANGE_EVENT || it.eventName == SNAPSHOT_EVENT })
                awaitSpans(1) { it.name == "span" }
                val span = spanExporter.exportedSpans.single { it.name == "span" }
                assertTrue(span.attributes.keys.none { it.startsWith("emb.app.state.") })
            },
        )
    }

    @Test
    fun `span and log processors registered by the app see the same state data as exporters`() {
        val seen = Collections.synchronizedList(ArrayList<Pair<String?, Map<String, Any>>>())
        val processor = FakeLogRecordProcessor { record -> seen.add(record.eventName to record.attributes.toMap()) }
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = { embrace.addLogRecordProcessor(processor) },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logMessage("hello", Severity.INFO)
                }
            },
            assertAction = {
                getSingleSessionEnvelope()
                val change = seen.single { it.first == CHANGE_EVENT && it.second[NEW_VALUE] == "a" }.second
                assertTrue(change[SEQ] is Long)
                val log = seen.single { it.first == null && it.second.containsKey("emb.app.state.value.test") }.second
                assertEquals("a", log["emb.app.state.value.test"])
                assertEquals(change[SEQ], log[SEQ])
                assertTrue(seen.any { it.first == SNAPSHOT_EVENT })
            },
        )
    }

    @Test
    fun `with every state value shown on its spans an app's span processor still cannot write under the reserved prefix`() {
        assertProcessorCannotWriteUnderReservedPrefix(AppStateRendering.VERBOSE)
    }

    @Test
    fun `whatever an app puts under the logged-at key is missing from the payload and untouched at the app's own exporter`() {
        testRule.assertAppValueUnderLoggedAtKeyIsNotStored(stateV2RemoteConfig(), logExporter) { stored ->
            // the log is stamped as any other
            assertNotNull(stored.attr(PACKED))
        }
    }

    private fun assertProcessorCannotWriteUnderReservedPrefix(rendering: AppStateRendering) {
        val forged = "emb.app.state.forged"
        val processor = FakeSpanProcessor(
            onStartAction = { span ->
                if (span.name == "target") {
                    span.setStringAttribute("$forged.string", "x")
                    span.setBooleanAttribute("$forged.boolean", true)
                    span.setLongAttribute("$forged.long", 1L)
                    span.setDoubleAttribute("$forged.double", 1.0)
                    span.setStringListAttribute("$forged.strings", listOf("x"))
                    span.setBooleanListAttribute("$forged.booleans", listOf(true))
                    span.setLongListAttribute("$forged.longs", listOf(1L))
                    span.setDoubleListAttribute("$forged.doubles", listOf(1.0))
                    span.setByteArrayAttribute("$forged.bytes", byteArrayOf(1))
                    span.setAnyValueAttribute("$forged.any", AnyValue.StringValue("x"))
                    span.setStringAttribute("emb.app.state.seq", "forged")
                    span.setStringAttribute("mine.string", "kept")
                    span.setLongAttribute("mine.long", 7L)
                }
            },
            // the span can also be written to as it ends
            onEndingAction = { span ->
                if (span.name == "target") {
                    span.setStringAttribute("$forged.late", "x")
                    span.setAnyValueAttribute("$forged.late.any", AnyValue.LongValue(1L))
                    span.setStringAttribute("emb.app.state.end_seq", "forged")
                    span.setStringAttribute("mine.late", "kept")
                }
            },
        )
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = rendering)),
            persistedRemoteConfig = stateV2RemoteConfig(),
            registerLogExporter = false,
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(processor)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.startSpan("target")?.stop()
                }
            },
            assertAction = {
                assertEquals(listOf("target"), processor.endingSpanNames.filter { it == "target" })
                val inPayload = getSingleSessionEnvelope().data.spans.orEmpty().single { it.name == "target" }
                val keys = inPayload.attributes.orEmpty().mapNotNull { it.key }
                assertTrue("$rendering $keys", keys.none { it.startsWith(forged) })
                assertTrue(checkNotNull(inPayload.attr(SEQ)).toLong() > 0)
                assertNull(inPayload.attr(END_SEQ))
                assertEquals("kept", inPayload.attr("mine.string"))
                assertEquals("7", inPayload.attr("mine.long"))
                assertEquals("kept", inPayload.attr("mine.late"))

                val exported = spanExporter.exportedSpans.single { it.name == "target" }
                assertTrue("$rendering ${exported.attributes.keys}", exported.attributes.keys.none { it.startsWith(forged) })
                assertTrue(exported.attributes[SEQ] is Long)
                assertNull(exported.attributes[END_SEQ])
                assertEquals("kept", exported.attributes["mine.string"])
                assertEquals("kept", exported.attributes["mine.late"])
            },
        )
    }

    private fun changeEvents(value: String): Int =
        logExporter.exportedLogs.count { it.eventName == CHANGE_EVENT && it.attributes[NEW_VALUE] == value }

    private fun LogRecordData.stateValues(): Map<String, Any> = attributes.valuesUnder("emb.app.state.value.")

    private fun SpanData.values(prefix: String): Map<String, Any> = attributes.valuesUnder(prefix)

    private fun SpanData.carriesNoValues(): Boolean =
        attributes.keys.none { it.startsWith("emb.app.state.value") || it.startsWith("emb.app.state.end_value") }

    private fun Map<String, Any>.valuesUnder(prefix: String): Map<String, Any> =
        filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }

    private fun Span.changeNumber(state: String, value: String): Long =
        checkNotNull(events).single { it.stateName() == state && it.attr(NEW_VALUE) == value }.sequence()

    private companion object {
        const val PACKED = "emb.app.state.packed"
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val CHANGE_EVENT = "emb.app.state.change"
        const val SNAPSHOT_EVENT = "emb.app.state.snapshot"
        const val BEFORE_ANY_VALUE_MS = 3_600_000L
        const val MANY_CHANGES = 150
        const val QUEUE_CAPACITY = 1000
        const val OVERFLOW = 5
        const val MOST_EVENTS_ON_A_SPAN = 128
    }
}
