package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What an app's own exporters and processors get of state where v2 runs, in each rendering.
 */
@RunWith(AndroidJUnit4::class)
internal class StateExporterTest : StateV2TestBase() {

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `exported logs carry per-state attributes and no packed value`() {
        assertPlainStampOnLogs(ASSOCIATION)
    }

    @Test
    fun `exported logs carry per-state attributes in verbose mode too`() {
        assertPlainStampOnLogs(VERBOSE)
    }

    @Test
    fun `association mode exports span sequence numbers without values`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("at-start")
                    val span = embrace.startSpan("changed")
                    reportTestV2("at-end")
                    span.stop()
                }
            },
            assertAction = {
                val embraceSpan = getSingleSessionEnvelope().spanNamed("changed")
                val exported = spanExporter.exportedSpans.single { it.name == "changed" }
                assertEquals(embraceSpan.longAttribute(SEQ), exported.attributes[SEQ])
                assertEquals(embraceSpan.longAttribute(END_SEQ), exported.attributes[END_SEQ])
                assertTrue(exported.attributes.keys.none { it.startsWith(VALUE_PREFIX) || it.startsWith(END_VALUE_PREFIX) })
            },
        )
    }

    @Test
    fun `verbose spans export start values plus changed end values while Embrace's copy has none`() {
        testRule.runTest(
            instrumentedConfig = VERBOSE,
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("at-start")
                    val span = embrace.startSpan("changed")
                    reportTestV2("at-end")
                    span.stop()
                }
            },
            assertAction = {
                val embraceSpan = getSingleSessionEnvelope().spanNamed("changed")
                assertTrue(embraceSpan.attributes.orEmpty().none { it.key?.startsWith(VALUE_PREFIX) == true })
                assertTrue(embraceSpan.attributes.orEmpty().none { it.key?.startsWith(END_VALUE_PREFIX) == true })

                val exported = spanExporter.exportedSpans.single { it.name == "changed" }
                assertEquals("at-start", exported.attributes["$VALUE_PREFIX$NAME"])
                assertEquals("at-end", exported.attributes["$END_VALUE_PREFIX$NAME"])
                assertNull(exported.attributes["$END_VALUE_PREFIX$SCREEN"])
                assertTrue(exported.attributes.containsKey("$VALUE_PREFIX$SCREEN"))
                assertEquals(embraceSpan.longAttribute(SEQ), exported.attributes[SEQ])
                assertEquals(embraceSpan.longAttribute(END_SEQ), exported.attributes[END_SEQ])
            },
        )
    }

    @Test
    fun `verbose span retained by an app processor from onStart exposes end values after ending`() {
        val kept = mutableListOf<ReadWriteSpan>()
        val processor = FakeSpanProcessor(onStartAction = { if (it.name == "kept") kept.add(it) })
        testRule.runTest(
            instrumentedConfig = VERBOSE,
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addSpanProcessor(processor) },
            testCaseAction = {
                recordSession {
                    reportTestV2("at-start")
                    val span = embrace.startSpan("kept")
                    reportTestV2("at-end")
                    span.stop()
                }
            },
            assertAction = {
                val attributes = kept.single().attributes
                assertEquals("at-start", attributes["$VALUE_PREFIX$NAME"])
                assertEquals("at-end", attributes["$END_VALUE_PREFIX$NAME"])
                assertEquals("at-end", kept.single().toSpanData().attributes["$END_VALUE_PREFIX$NAME"])
            },
        )
    }

    @Test
    fun `app exporter receives one change event per recorded change and a snapshot per part start`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestV2("first", attributes = mapOf("test.reason" to "why"))
                    reportTestV2("second")
                }
                reportTestV2("between")
                recordSession()
            },
            assertAction = {
                val changeLogs = getSessionEnvelopes(2).map { it.changeLog() }
                val listedSeqs = changeLogs.flatMap { log -> log.events.orEmpty().map { checkNotNull(it.longAttribute(SEQ)) } }
                val changeEvents = logExporter.exportedLogs.filter { it.eventName == "emb.app.state.change" }
                assertEquals(listedSeqs, changeEvents.map { it.attributes[SEQ] })
                assertTrue(testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).submitCount > 0)

                val first = changeEvents.single { it.attributes[NEW_VALUE] == "first" }
                assertEquals(NAME, first.attributes["emb.app.state.name"])
                assertEquals("unknown", first.attributes["emb.app.state.previous_value"])
                assertEquals("why", first.attributes["test.reason"])
                assertEquals("state", first.attributes["emb.type"])
                assertTrue(changeEvents.none { it.attributes[NEW_VALUE] == "between" })

                val snapshots = logExporter.exportedLogs.filter { it.eventName == "emb.app.state.snapshot" }
                assertEquals(changeLogs.map { it.longAttribute(INITIAL_SEQ) }, snapshots.map { it.attributes[SEQ] })
                assertEquals("between", snapshots.last().attributes["$VALUE_PREFIX$NAME"])
                changeLogs.zip(snapshots).forEach { (changeLog, snapshot) ->
                    changeLog.initialValues().forEach { (state, value) -> assertEquals(value, snapshot.attributes["$VALUE_PREFIX$state"]) }
                }

                (changeEvents + snapshots).forEach { event ->
                    assertTrue(event.attributes.keys.none { it == PACKED || it.contains("session") })
                }
                changeEvents.forEach { event -> assertTrue(event.attributes.keys.none { it.startsWith(VALUE_PREFIX) }) }

                assertTrue(spanExporter.exportedSpans.none { it.name == "emb-states" })
                assertTrue(spanExporter.exportedSpans.all { it.events.size <= 128 })
            },
        )
    }

    @Test
    fun `verbose change events include all state values`() {
        testRule.runTest(
            instrumentedConfig = VERBOSE,
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession { reportTestV2("first") }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val change = logExporter.exportedLogs.single {
                    it.eventName == "emb.app.state.change" && it.attributes[NEW_VALUE] == "first"
                }
                val expected = changeLog.valuesAt(change.attributes[SEQ] as Long)
                expected.forEach { (state, value) -> assertEquals(value, change.attributes["$VALUE_PREFIX$state"]) }
            },
        )
    }

    @Test
    fun `span-only apps get verbose spans and no replay`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            harnessLogExporter = false,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("at-start")
                    val span = embrace.startSpan("changed")
                    reportTestV2("at-end")
                    span.stop()
                }
            },
            assertAction = {
                getSingleSessionEnvelope()
                // with no log receiver the replay is not built, and the rendering is verbose
                assertEquals(0, testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).submitCount)
                val exported = spanExporter.exportedSpans.single { it.name == "changed" }
                assertEquals("at-start", exported.attributes["$VALUE_PREFIX$NAME"])
                assertEquals("at-end", exported.attributes["$END_VALUE_PREFIX$NAME"])
            },
        )
    }

    @Test
    fun `app processor writes to reserved state keys are ignored on every setter`() {
        val spanProcessor = StemWritingSpanProcessor()
        val logProcessor = FakeLogRecordProcessor(onEmitAction = { log ->
            log.writeUnderStem()
            log.removeAttribute(SEQ)
            log.removeAttribute("$VALUE_PREFIX$NAME")
        })
        val logKeysAfterWrites = mutableMapOf<String, Set<String>>()
        val laterLogProcessor = FakeLogRecordProcessor(onEmitAction = { log ->
            logKeysAfterWrites[log.body.toString()] = log.attributes.keys.filter { it.startsWith(STEM) }.toSet()
        })
        var sdkWriteAccepted = true
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = {
                embrace.addSpanProcessor(spanProcessor)
                embrace.addLogRecordProcessor(logProcessor)
                embrace.addLogRecordProcessor(laterLogProcessor)
                embrace.addSpanExporter(spanExporter)
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    embrace.startSpan("written").apply {
                        sdkWriteAccepted = addAttribute(SEQ, "1")
                        stop()
                    }
                    embrace.logInfo("written")
                    embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger").emit(
                        body = "written by the app",
                        severityNumber = SeverityNumber.INFO,
                    ) {
                        setStringAttribute("$VALUE_PREFIX$NAME", "not the value")
                        setStringAttribute(PACKED, "not the stamp")
                    }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val seq = checkNotNull(envelope.changeLog().changesOf(NAME).single().longAttribute(SEQ))
                assertFalse(sdkWriteAccepted)

                assertEquals(setOf(SEQ), spanProcessor.keysAfterStartWrites)
                assertEquals(setOf(SEQ), spanProcessor.keysAfterEndingWrites)
                val embraceSpan = envelope.spanNamed("written")
                val spanStateKeys = embraceSpan.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(STEM) }
                assertEquals(listOf(SEQ), spanStateKeys)
                assertEquals(seq, embraceSpan.longAttribute(SEQ))
                val exportedSpan = spanExporter.exportedSpans.single { it.name == "written" }
                assertEquals(setOf(SEQ), exportedSpan.attributes.keys.filter { it.startsWith(STEM) }.toSet())

                val stamped = setOf(SEQ, "$VALUE_PREFIX$NAME")
                assertTrue(logKeysAfterWrites.getValue("written").containsAll(stamped))
                assertTrue(logKeysAfterWrites.getValue("written").none { it.startsWith("${STEM}written") })
                val embraceLog = allLogs().single { it.body == "written" }
                assertEquals(listOf(PACKED, SEQ), embraceLog.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(STEM) })
                assertEquals(seq, embraceLog.seq())
                assertEquals("first", embraceLog.packedValues()[NAME])
                val exportedLog = logExporter.exportedLogs.single { it.body == "written" }
                assertEquals(seq, exportedLog.attributes[SEQ])
                assertEquals("first", exportedLog.attributes["$VALUE_PREFIX$NAME"])
                assertTrue(exportedLog.attributes.keys.none { it.startsWith("${STEM}written") })

                val appLog = allLogs().single { it.body == "written by the app" }
                assertEquals("first", appLog.packedValues()[NAME])
                assertNull(appLog.attribute("$VALUE_PREFIX$NAME"))
                assertEquals("first", logExporter.exportedLogs.single { it.body == "written by the app" }.attributes["$VALUE_PREFIX$NAME"])
            },
        )
    }

    @Test
    fun `a change event carries the SDK's record id and the change log keeps the state's own`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("first", attributes = mapOf(RECORD_ID to "the state's own"))
                }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().changeLog().changesOf(NAME).single()
                assertEquals("the state's own", change.attribute(RECORD_ID))
                val event = logExporter.exportedLogs.single {
                    it.eventName == "emb.app.state.change" && it.attributes[NEW_VALUE] == "first"
                }
                val recordId = checkNotNull(event.attributes[RECORD_ID])
                assertTrue(recordId != "the state's own")
            },
        )
    }

    @Test
    fun `app resource cannot override the process identifier that replay events reference`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = {
                embrace.setResourceAttribute(PROCESS_IDENTIFIER, "set by the app")
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession { reportTestV2("first") }
            },
            assertAction = {
                val sessionProcess = getSingleSessionEnvelope().changeLog().attribute(PROCESS_IDENTIFIER)
                val event = logExporter.exportedLogs.first { it.eventName == "emb.app.state.change" }
                val resourceProcess = event.resource.attributes[PROCESS_IDENTIFIER]
                assertEquals(sessionProcess, resourceProcess)
                assertEquals(resourceProcess, event.attributes["emb.entity.id"])
            },
        )
    }

    @Test
    fun `app logs reusing the crash or exit emb type still get the live stamp`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                    listOf("sys.android.native_crash", "sys.exit").forEach { type ->
                        logger.emit(body = type, severityNumber = SeverityNumber.INFO) { setStringAttribute("emb.type", type) }
                    }
                }
            },
            assertAction = {
                listOf("sys.android.native_crash", "sys.exit").forEach { type ->
                    val exported = logExporter.exportedLogs.single { it.body == type }
                    assertEquals("first", exported.attributes["$VALUE_PREFIX$NAME"])
                    assertTrue(exported.attributes.containsKey(SEQ))
                }
            },
        )
    }

    private fun assertPlainStampOnLogs(config: FakeInstrumentedConfig) {
        testRule.runTest(
            instrumentedConfig = config,
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    embrace.logInfo("in the part")
                }
                embrace.logInfo("in the background")
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                listOf("in the part", "in the background").forEach { body ->
                    val embraceLog = allLogs().single { it.body == body }
                    val exported = logExporter.exportedLogs.single { it.body == body }
                    assertEquals(embraceLog.seq(), exported.attributes[SEQ])
                    embraceLog.packedValues().forEach { (state, value) -> assertEquals(value, exported.attributes["$VALUE_PREFIX$state"]) }
                    assertFalse(exported.attributes.containsKey(PACKED))
                    assertTrue(exported.attributes.values.all { it is String || it is Long || it is Boolean })
                }
                assertEquals("first", logExporter.exportedLogs.single { it.body == "in the part" }.attributes["$VALUE_PREFIX$NAME"])
                val background = logExporter.exportedLogs.single { it.body == "in the background" }
                assertEquals("Backgrounded", background.attributes["$VALUE_PREFIX$SCREEN"])
                assertEquals("system", background.attributes["emb.app.state.value_type.$SCREEN"])
                assertNull(background.attributes["emb.app.state.value_type.$NAME"])
                assertTrue(changeLog.changesOf(NAME).isNotEmpty())
            },
        )
    }

    private fun EmbracePayloadAssertionInterface.allLogs(): List<Log> = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }

    private fun AttributesMutator.writeUnderStem() {
        setStringAttribute("${STEM}written.string", "x")
        setBooleanAttribute("${STEM}written.boolean", true)
        setLongAttribute("${STEM}written.long", 1)
        setDoubleAttribute("${STEM}written.double", 1.0)
        setStringListAttribute("${STEM}written.strings", listOf("x"))
        setBooleanListAttribute("${STEM}written.booleans", listOf(true))
        setLongListAttribute("${STEM}written.longs", listOf(1))
        setDoubleListAttribute("${STEM}written.doubles", listOf(1.0))
        setByteArrayAttribute("${STEM}written.bytes", byteArrayOf(1))
        setAnyValueAttribute("${STEM}written.any", AnyValue.StringValue("x"))
        setLongAttribute(SEQ, 999_999)
    }

    private companion object {
        const val STEM = "emb.app.state."
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val PACKED = "emb.app.state.packed"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val INITIAL_SEQ = "emb.app.state.initial_seq"
        const val VALUE_PREFIX = "emb.app.state.value."
        const val END_VALUE_PREFIX = "emb.app.state.end_value."
        const val SCREEN = "screen-automatic"
        const val RECORD_ID = "log.record.uid"
        const val PROCESS_IDENTIFIER = "emb.process_identifier"

        val ASSOCIATION = FakeInstrumentedConfig()
        val VERBOSE = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(stateRendering = "verbose"))
    }
}

/**
 * App span processor that attempts reserved-prefix writes in onStart and onEnding and records which reserved keys are visible
 * afterwards.
 */
private class StemWritingSpanProcessor : SpanProcessor {

    @Volatile
    var keysAfterStartWrites: Set<String> = emptySet()

    @Volatile
    var keysAfterEndingWrites: Set<String> = emptySet()

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        if (span.name == "written") {
            span.writeStemAttributes()
            keysAfterStartWrites = span.attributes.keys.filter { it.startsWith("emb.app.state.") }.toSet()
        }
    }

    override fun onEnding(span: ReadWriteSpan) {
        if (span.name == "written") {
            span.writeStemAttributes()
            keysAfterEndingWrites = span.attributes.keys.filter { it.startsWith("emb.app.state.") }.toSet()
        }
    }

    override fun onEnd(span: ReadableSpan) {
    }

    override fun isStartRequired(): Boolean = true

    override fun isOnEndingRequired(): Boolean = true

    override fun isEndRequired(): Boolean = false

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    private fun AttributesMutator.writeStemAttributes() {
        setStringAttribute("emb.app.state.written.string", "x")
        setBooleanAttribute("emb.app.state.written.boolean", true)
        setLongAttribute("emb.app.state.written.long", 1)
        setDoubleAttribute("emb.app.state.written.double", 1.0)
        setStringListAttribute("emb.app.state.written.strings", listOf("x"))
        setBooleanListAttribute("emb.app.state.written.booleans", listOf(true))
        setLongListAttribute("emb.app.state.written.longs", listOf(1))
        setDoubleListAttribute("emb.app.state.written.doubles", listOf(1.0))
        setByteArrayAttribute("emb.app.state.written.bytes", byteArrayOf(1))
        setAnyValueAttribute("emb.app.state.written.any", AnyValue.StringValue("x"))
        setLongAttribute("emb.app.state.seq", 999_999)
    }
}
