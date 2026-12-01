package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import android.os.Looper
import io.embrace.android.embracesdk.fakes.StressStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.config.instrumented.schema.StateRendering
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * What an app's own exporters and processors see of state when the second version of state capture runs.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ExportersTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    private lateinit var setup: EmbraceSetupInterface

    private val keyedValues = "emb.app.state.value."
    private val flushes = AtomicInteger()
    private val logExporter = RecordingLogExporter()
    private val spanExporter = RecordingSpanExporter()

    @Test
    fun `with a log exporter and the default rendering exported logs carry each state's value and the sequence number`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addExporters() },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    clock.tick(10)
                    findDataSource<StressStateDataSource>().onStateChange("busy", clock.now())
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val log = logExporter.exportedLogs.single { it.body == "hello" }
                val seq = log.attributes[StateAttributes.SEQ]
                assertTrue("seq was $seq", seq is Long)
                val values = log.plainValues()
                assertEquals(changeLog.valuesAt(seq as Long), values)
                assertEquals("a", values["test"])
                assertEquals("busy", values["stress"])
                assertTrue(values.keys.containsAll(listOf("network", "power", "test", "stress")))
                assertNull(log.attributes[StateAttributes.PACKED])

                val replayed = logExporter.exportedLogs.filter { it.isReplay() }
                assertTrue(replayed.isNotEmpty())
                replayed.forEach { assertNoSessionIdentity(it) }
                val changes = replayed.filter { it.eventName == StateAttributes.CHANGE_EVENT_NAME }
                assertTrue(changes.isNotEmpty())
                changes.forEach { assertTrue(it.plainValues().isEmpty()) }
                val snapshot = replayed.single { it.eventName == StateAttributes.SNAPSHOT_EVENT_NAME }
                assertEquals(changeLog.valuesAt(changeLog.attr(StateAttributes.INITIAL_SEQ)!!.toLong()), snapshot.plainValues())
            },
        )
    }

    @Test
    fun `with a log exporter and the verbose rendering exported logs carry each state's value and the sequence number`() {
        testRule.runTest(
            instrumentedConfig = verbose(),
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addExporters() },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    clock.tick(10)
                    findDataSource<StressStateDataSource>().onStateChange("busy", clock.now())
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val log = logExporter.exportedLogs.single { it.body == "hello" }
                val seq = log.attributes[StateAttributes.SEQ]
                assertTrue("seq was $seq", seq is Long)
                assertEquals(changeLog.valuesAt(seq as Long), log.plainValues())
                assertNull(log.attributes[StateAttributes.PACKED])

                val replayed = logExporter.exportedLogs.filter { it.isReplay() }
                replayed.forEach { assertNoSessionIdentity(it) }
                val changes = replayed.filter { it.eventName == StateAttributes.CHANGE_EVENT_NAME }
                assertTrue(changes.isNotEmpty())
                changes.forEach { assertEquals(changeLog.valuesAt(it.seqValue()), it.plainValues()) }
                val snapshot = replayed.single { it.eventName == StateAttributes.SNAPSHOT_EVENT_NAME }
                assertEquals(changeLog.valuesAt(changeLog.attr(StateAttributes.INITIAL_SEQ)!!.toLong()), snapshot.plainValues())
            },
        )
    }

    @Test
    fun `with the verbose rendering exported spans carry the start values and the end values of states that changed`() {
        testRule.runTest(
            instrumentedConfig = verbose(),
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addExporters() },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("before", clock.now())
                    clock.tick(10)
                    val span = embrace.startSpan("work")
                    clock.tick(10)
                    findDataSource<TestStateDataSource>().onStateChange("during", clock.now())
                    clock.tick(10)
                    span?.stop()
                }
            },
            assertAction = {
                val exported = spanExporter.exportedSpans.single { it.name == "work" }
                val starts = exported.attributes.filterKeys { it.startsWith(keyedValues) }
                assertEquals("before", starts["${keyedValues}test"])
                assertTrue(starts.keys.containsAll(listOf("${keyedValues}network", "${keyedValues}power", "${keyedValues}stress")))
                val ends = exported.attributes.filterKeys { it.startsWith(StateAttributes.END_VALUE_PREFIX) }
                assertEquals(mapOf("${StateAttributes.END_VALUE_PREFIX}test" to "during"), ends)
                assertNotNull(exported.attributes[StateAttributes.SEQ])
                assertNotNull(exported.attributes[StateAttributes.END_SEQ])
                assertNoStateValues(getSingleSessionEnvelope(), "work")
            },
        )
    }

    @Test
    fun `with the association rendering exported spans carry only the sequence numbers`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                addExporters()
            },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("before", clock.now())
                    clock.tick(10)
                    val span = embrace.startSpan("work")
                    clock.tick(10)
                    findDataSource<TestStateDataSource>().onStateChange("during", clock.now())
                    clock.tick(10)
                    span?.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val exported = spanExporter.exportedSpans.single { it.name == "work" }
                assertTrue(exported.attributes.keys.none { it.startsWith(keyedValues) || it.startsWith(StateAttributes.END_VALUE_PREFIX) })
                val start = exported.attributes[StateAttributes.SEQ].toString().toLong()
                val end = exported.attributes[StateAttributes.END_SEQ].toString().toLong()
                assertEquals("before", changeLog.valuesAt(start)["test"])
                assertEquals("during", changeLog.valuesAt(end)["test"])
                assertTrue(end > start)
                val stored = checkNotNull(part.data.spans?.single { it.name == "work" })
                assertEquals(start.toString(), stored.attr(StateAttributes.SEQ))
                assertEquals(end.toString(), stored.attr(StateAttributes.END_SEQ))
                assertNoStateValues(part, "work")
            },
        )
    }

    @Test
    fun `with a log exporter one change record is replayed per change in the change log`() {
        lateinit var preSessionValue: String
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = { addExporters() },
            testCaseAction = {
                preSessionValue = "before-any-part"
                findDataSource<TestStateDataSource>().onStateChange(preSessionValue, clock.now())
                clock.tick(10)
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    clock.tick(10)
                    findDataSource<StressStateDataSource>().onStateChange("busy", clock.now(), mapOf("stress.detail" to "x"))
                    clock.tick(10)
                    findDataSource<TestStateDataSource>().onStateChange("b", clock.now())
                    findDataSource<TestStateDataSource>().onStateChange("b", clock.now())
                    // more than the state's own limit allows
                    repeat(120) { findDataSource<TestStateDataSource>().onStateChange("n$it", clock.now()) }
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                val listed = changeLog.stateEvents()
                assertEquals(100, listed.count { it.name == "emb-state-test" })
                assertTrue(listed.any { it.name == "emb-state-stress" })

                val changes = logExporter.exportedLogs.filter { it.eventName == StateAttributes.CHANGE_EVENT_NAME }
                assertEquals(listed.map { it.seq() }, changes.map { it.seqValue() })
                listed.zip(changes).forEach { (event, record) ->
                    val name = checkNotNull(event.name).removePrefix(StateAttributes.CHANGE_LOG_EVENT_PREFIX)
                    assertEquals(name, record.attributes[StateAttributes.NAME])
                    assertEquals(event.attr(StateAttributes.NEW_VALUE), record.attributes[StateAttributes.NEW_VALUE])
                    val previous = changeLog.valuesAt(event.seq() - 1)[name]
                    assertEquals(previous, record.attributes[StateAttributes.PREVIOUS_VALUE])
                }
                assertEquals("x", changes.first { it.attributes[StateAttributes.NAME] == "stress" }.attributes["stress.detail"])
                assertTrue(changes.none { it.attributes[StateAttributes.NEW_VALUE] == preSessionValue })
                assertTrue(changes.none { it.attributes[StateAttributes.NEW_VALUE] == "n110" })

                val snapshots = logExporter.exportedLogs.filter { it.eventName == StateAttributes.SNAPSHOT_EVENT_NAME }
                assertEquals(1, snapshots.size)
                assertEquals(changeLog.attr(StateAttributes.INITIAL_SEQ)!!.toLong(), snapshots.single().seqValue())

                assertNoReplayInPayload()
            },
        )
    }

    @Test
    fun `an app's log processor sees the plain values in place of its own and is handed the replayed events`() {
        val seen = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()
        val processor = FakeLogRecordProcessor { log ->
            seen.add((log.eventName ?: log.body?.toString().orEmpty()) to log.attributes.toMap())
        }
        lateinit var logger: Logger
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                addExporters()
                embrace.addLogRecordProcessor(processor)
            },
            testCaseAction = {
                logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    logger.emit(body = "via-otel") {
                        setStringAttribute(keyedValues + "test", "set-by-app")
                        setStringAttribute(StateAttributes.PACKED, "set-by-app")
                    }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val processed = seen.single { it.first == "via-otel" }.second
                val exported = logExporter.exportedLogs.single { it.body == "via-otel" }.attributes
                assertEquals("a", processed[keyedValues + "test"])
                assertEquals("", processed[StateAttributes.PACKED])
                assertEquals(exported[StateAttributes.SEQ], processed[StateAttributes.SEQ])
                assertEquals(
                    exported.filterKeys { it.startsWith(StateAttributes.STEM) },
                    processed.filterKeys { it.startsWith(StateAttributes.STEM) },
                )
                val changes = seen.filter { it.first == StateAttributes.CHANGE_EVENT_NAME }
                assertEquals(changeLog.stateEvents().size, changes.size)
                assertEquals(1, seen.count { it.first == StateAttributes.SNAPSHOT_EVENT_NAME })
            },
        )
    }

    @Test
    fun `a full replay queue leaves change events out and counts them`() {
        val replayed = mutableListOf<LogRecordData>()
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = { setup = this },
            preSdkStartAction = { addExporters() },
            testCaseAction = {
                val replayWorker = setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker)
                session {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    flush(logExporter, spanExporter)
                    logExporter.exportedLogs.clear()
                    replayWorker.blockingMode = true
                    repeat(1005) { findDataSource<StressStateDataSource>().onStateChange("v$it", clock.now()) }
                    flush(logExporter, spanExporter)
                    assertTrue(logExporter.exportedLogs.none { it.isReplay() })
                    replayWorker.runCurrentlyBlocked()
                    replayWorker.blockingMode = false
                    flush(logExporter, spanExporter)
                    replayed.addAll(logExporter.exportedLogs)
                }
                session { }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val changes = replayed.filter { it.eventName == StateAttributes.CHANGE_EVENT_NAME }
                assertEquals(1000, changes.size)
                val numbers = changes.map { it.seqValue() }
                assertEquals(numbers.sorted(), numbers)
                assertEquals(numbers.distinct(), numbers)
                val listedEvents = parts[0].requireChangeLog().stateEvents()
                val listed = listedEvents.map { it.seq() }
                assertEquals(1005, listedEvents.count { it.name == "emb-state-stress" })
                assertTrue(listed.containsAll(numbers))
                assertTrue(numbers.size < listed.size)
                // the queue also held any other state's change made while the worker was held, so count what was made
                val lastStress = listedEvents.last { it.name == "emb-state-stress" }.seq()
                val made = listed.count { it >= numbers.first() && it <= lastStress }
                assertTrue(made > 1000)
                assertEquals(numbers.first(), listed.first { it >= numbers.first() })
                assertEquals((made - 1000).toString(), parts[0].partSpan().attr(DROP_CHANGE_EVENT))
                assertNull(parts[1].partSpan().attr(DROP_CHANGE_EVENT))
            },
        )
    }

    @Test
    fun `a span processor can read the end values from the span it was handed at start`() {
        var kept: ReadWriteSpan? = null
        var runningAttributes: Map<String, Any>? = null
        val processor = FakeSpanProcessor(onStartAction = { if (it.name == "work") kept = it })
        testRule.runTest(
            instrumentedConfig = verbose(),
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                addExporters()
                embrace.addSpanProcessor(processor)
            },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("before", clock.now())
                    clock.tick(10)
                    val span = embrace.startSpan("work")
                    clock.tick(10)
                    findDataSource<TestStateDataSource>().onStateChange("during", clock.now())
                    clock.tick(10)
                    runningAttributes = kept?.attributes
                    span?.stop()
                }
            },
            assertAction = {
                val running = checkNotNull(runningAttributes)
                assertEquals("before", running["${keyedValues}test"])
                assertTrue(running.keys.none { it.startsWith(StateAttributes.END_VALUE_PREFIX) })
                val attributes = checkNotNull(kept).attributes
                assertEquals("before", attributes["${keyedValues}test"])
                assertEquals("during", attributes["${StateAttributes.END_VALUE_PREFIX}test"])
            },
        )
    }

    @Test
    fun `a span processor cannot write under the state prefix with the association rendering`() {
        checkProcessorWrites(StateRendering.ASSOCIATION)
    }

    @Test
    fun `a span processor cannot write under the state prefix with the verbose rendering`() {
        checkProcessorWrites(StateRendering.VERBOSE)
    }

    private fun checkProcessorWrites(rendering: StateRendering) {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(stateRendering = rendering)),
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                addExporters()
                embrace.addSpanProcessor(WritingProcessor())
            },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.startSpan("work")?.stop()
                }
            },
            assertAction = {
                val stored = checkNotNull(getSingleSessionEnvelope().data.spans?.single { it.name == "work" })
                val exported = spanExporter.exportedSpans.single { it.name == "work" }
                val storedKeys = stored.attributes.orEmpty().mapNotNull { it.key }
                val exportedKeys = exported.attributes.keys
                WRITES.forEach { kind ->
                    assertTrue("start $kind", "$ORDINARY_START.$kind" in storedKeys)
                    assertTrue("ending $kind", "$ORDINARY_ENDING.$kind" in storedKeys)
                    assertTrue("start $kind exported", "$ORDINARY_START.$kind" in exportedKeys)
                    assertTrue("ending $kind exported", "$ORDINARY_ENDING.$kind" in exportedKeys)
                }
                val written = listOf("${StateAttributes.STEM}app.start", "${StateAttributes.STEM}app.ending")
                assertTrue(storedKeys.none { key -> written.any { key.startsWith(it) } })
                assertTrue(exportedKeys.none { key -> written.any { key.startsWith(it) } })
            },
        )
    }

    @Test
    fun `the resource an exporter sees carries the process identifier of the spans and the replayed events`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            preSdkStartAction = {
                addExporters()
                embrace.setResourceAttribute(PROCESS_ID, "set-by-the-app")
            },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val id = checkNotNull(part.partSpan().attr(PROCESS_ID))
                assertTrue(id != "set-by-the-app")
                assertEquals(id, part.requireChangeLog().attr(PROCESS_ID))
                assertEquals(id, logExporter.exportedLogs.first { it.body == "hello" }.resource.attributes[PROCESS_ID])
                assertEquals(id, spanExporter.exportedSpans.first().resource.attributes[PROCESS_ID])
                val replayed = logExporter.exportedLogs.filter { it.isReplay() }
                assertTrue(replayed.isNotEmpty())
                replayed.forEach {
                    assertEquals(id, it.attributes[StateAttributes.ENTITY_ID])
                    assertEquals(id, it.resource.attributes[PROCESS_ID])
                }
            },
        )
    }

    @Test
    fun `stamps and links see a transition before disk does, while its replay waits for disk`() {
        testRule.runTest(
            preSdkStartAction = { addExporters() },
            persistedRemoteConfig = stateV2RemoteConfig(),
            setupAction = { setup = this },
            testCaseAction = {
                val persistence = setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                session {
                    flush(logExporter, spanExporter)
                    logExporter.exportedLogs.clear()
                    persistence.blockingMode = true
                    findDataSource<TestStateDataSource>().onStateChange("waiting", clock.now())
                    clock.tick(10)
                    embrace.logInfo("hello")
                    embrace.startSpan("work")?.stop()
                    flush(logExporter, spanExporter)
                    val logSeq = logExporter.exportedLogs.single { it.body == "hello" }.seqValue()
                    assertEquals("waiting", logExporter.exportedLogs.single { it.body == "hello" }.plainValues()["test"])
                    assertTrue(logExporter.exportedLogs.none { it.isReplay() })
                    persistence.runCurrentlyBlocked()
                    persistence.blockingMode = false
                    flush(logExporter, spanExporter)
                    val spanSeq = spanExporter.exportedSpans.single { it.name == "work" }.attributes[StateAttributes.SEQ]
                    assertEquals(logSeq, spanSeq.toString().toLong())
                    val changes = logExporter.exportedLogs.filter {
                        it.eventName == StateAttributes.CHANGE_EVENT_NAME && it.attributes[StateAttributes.NAME] == "test"
                    }
                    assertEquals(listOf(logSeq), changes.map { it.seqValue() })
                    assertEquals("waiting", changes.single().attributes[StateAttributes.NEW_VALUE])
                }
            },
            assertAction = {
                getSingleSessionEnvelope().requireChangeLog()
            },
        )
    }

    @Test
    fun `an exporter-only app without credentials sees none of the feature yet`() {
        testRule.runTest(
            preSdkStartAction = { addExporters() },
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            testCaseAction = {
                session {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.startSpan("work")?.stop()
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                assertTrue(logExporter.exportedLogs.any { it.body == "hello" })
                assertTrue(spanExporter.exportedSpans.any { it.name == "work" })
                assertTrue(logExporter.exportedLogs.none { it.isReplay() })
                assertTrue(logExporter.exportedLogs.all { log -> log.attributes.keys.none { it.startsWith(StateAttributes.STEM) } })
                assertTrue(spanExporter.exportedSpans.all { span -> span.attributes.keys.none { it.startsWith(StateAttributes.STEM) } })
            },
        )
    }

    /**
     * Waits until an app's exporters have been handed everything produced so far. They run on a thread of their own, in order,
     * so a log and a span made now arriving means whatever came before has arrived.
     */
    private fun EmbraceActionInterface.flush(logs: RecordingLogExporter, spans: RecordingSpanExporter) {
        val marker = "flush-${flushes.incrementAndGet()}"
        embrace.logInfo(marker)
        embrace.startSpan(marker)?.stop()
        val deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS
        while (logs.exportedLogs.none { it.body == marker } || spans.exportedSpans.none { it.name == marker }) {
            check(System.currentTimeMillis() < deadline) { "exporters did not receive $marker" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun EmbracePreSdkStartInterface.addExporters() {
        embrace.addLogRecordExporter(logExporter)
        embrace.addSpanExporter(spanExporter)
    }

    private fun EmbraceActionInterface.session(action: EmbraceActionInterface.() -> Unit) {
        recordSession {
            action()
            flush(logExporter, spanExporter)
        }
    }

    private fun verbose() = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(stateRendering = StateRendering.VERBOSE))

    private fun Envelope<SessionPartPayload>.partSpan(): Span = checkNotNull(getSessionPartSpan())

    private fun LogRecordData.plainValues(): Map<String, String> =
        attributes.filterKeys { it.startsWith(keyedValues) }.entries.associate { it.key.removePrefix(keyedValues) to it.value.toString() }

    private fun LogRecordData.seqValue(): Long = attributes[StateAttributes.SEQ] as Long

    private fun LogRecordData.isReplay(): Boolean =
        eventName == StateAttributes.CHANGE_EVENT_NAME || eventName == StateAttributes.SNAPSHOT_EVENT_NAME

    private fun assertNoSessionIdentity(log: LogRecordData) {
        assertTrue(log.attributes["emb.session_part_id"]?.toString().isNullOrEmpty())
        assertTrue(log.attributes["emb.user_session_id"]?.toString().isNullOrEmpty())
        assertNull(log.attributes[StateAttributes.PACKED])
        assertEquals("state", log.attributes["emb.type"])
        assertNotNull(log.attributes[StateAttributes.ENTITY_ID])
        assertEquals(StateAttributes.ENTITY_TYPE_PROCESS, log.attributes[StateAttributes.ENTITY_TYPE])
    }

    private fun assertNoStateValues(part: Envelope<SessionPartPayload>, spanName: String) {
        val stored = checkNotNull(part.data.spans?.single { it.name == spanName })
        val keys = stored.attributes.orEmpty().mapNotNull { it.key }
        assertTrue(keys.none { it.startsWith(keyedValues) || it.startsWith(StateAttributes.END_VALUE_PREFIX) })
        assertTrue(keys.none { it.startsWith(StateAttributes.VALUE_TYPE_PREFIX) })
    }

    private fun EmbracePayloadAssertionInterface.assertNoReplayInPayload() {
        val logs = getSingleLogEnvelope().data.logs.orEmpty()
        assertTrue(logs.isNotEmpty())
        assertTrue(
            logs.none { log ->
                log.attributes.orEmpty().any { it.key == StateAttributes.NAME || (it.key == "emb.type" && it.data == "state") }
            }
        )
        assertTrue(logs.none { it.body.isNullOrEmpty() && it.attr(StateAttributes.NEW_VALUE) != null })
    }

    private class RecordingLogExporter : LogRecordExporter, InlineExporter<LogRecordData> {
        val exportedLogs = CopyOnWriteArrayList<LogRecordData>()

        override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
            exportedLogs.addAll(telemetry)
            return OperationResultCode.Success
        }

        override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = exportInline(telemetry)
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private class RecordingSpanExporter : SpanExporter, InlineExporter<SpanData> {
        val exportedSpans = CopyOnWriteArrayList<SpanData>()

        override fun exportInline(telemetry: List<SpanData>): OperationResultCode {
            exportedSpans.addAll(telemetry)
            return OperationResultCode.Success
        }

        override suspend fun export(telemetry: List<SpanData>): OperationResultCode = exportInline(telemetry)
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    /**
     * Writes under the state prefix and under an ordinary prefix, through every setter, as a span starts and as it ends.
     */
    private class WritingProcessor : SpanProcessor {
        override fun isStartRequired(): Boolean = true
        override fun isOnEndingRequired(): Boolean = true
        override fun isEndRequired(): Boolean = false

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            if (span.name == "work") {
                writeAll(span, "${StateAttributes.STEM}app.start", ORDINARY_START)
            }
        }

        override fun onEnding(span: ReadWriteSpan) {
            if (span.name == "work") {
                writeAll(span, "${StateAttributes.STEM}app.ending", ORDINARY_ENDING)
            }
        }

        override fun onEnd(span: ReadableSpan) {}
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

        private fun writeAll(span: ReadWriteSpan, stateStem: String, ordinaryStem: String) {
            listOf(stateStem, ordinaryStem).forEach { stem ->
                span.setStringAttribute("$stem.string", "v")
                span.setLongAttribute("$stem.long", 1L)
                span.setBooleanAttribute("$stem.boolean", true)
                span.setDoubleAttribute("$stem.double", 1.5)
                span.setStringListAttribute("$stem.string_list", listOf("a"))
                span.setLongListAttribute("$stem.long_list", listOf(1L))
                span.setBooleanListAttribute("$stem.boolean_list", listOf(true))
                span.setDoubleListAttribute("$stem.double_list", listOf(1.5))
                span.setByteArrayAttribute("$stem.bytes", byteArrayOf(1))
                span.setAnyValueAttribute("$stem.any", AnyValue.StringValue("v"))
            }
        }
    }

    private companion object {
        const val FLUSH_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
        const val PROCESS_ID = "emb.process_identifier"
        const val DROP_CHANGE_EVENT = "emb.private.applied_limit.state_change_event.drop"
        const val ORDINARY_START = "app.writes.start"
        const val ORDINARY_ENDING = "app.writes.ending"
        val WRITES = listOf(
            "string", "long", "boolean", "double", "string_list", "long_list", "boolean_list", "double_list", "bytes", "any"
        )
    }
}
