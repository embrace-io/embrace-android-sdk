@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationScopeInfo
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.LogAttributes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class EmbraceLogRecordProcessorTest {

    private lateinit var logRecordExporter: FakeLogRecordExporter
    private lateinit var processor: EmbraceLogRecordProcessor
    private lateinit var telemetryService: FakeInternalTelemetryService
    private val appAttributeKeys = AppAttributeKeysHandoff()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val limitedRecords = LimitedLogRecordHandoff()

    @Before
    fun setup() {
        logRecordExporter = FakeLogRecordExporter()
        telemetryService = FakeInternalTelemetryService()
        processor = createProcessor()
    }

    @Test
    fun `onEmit() should call export() on the LogRecordExporter`() {
        val readWriteLogRecord = FakeReadWriteLogRecord()
        processor.onEmit(readWriteLogRecord)

        val logRecordData = logRecordExporter.exportedLogs.single()
        assertEquals(readWriteLogRecord, logRecordData)
    }

    @Test
    fun `expected attributes added to every non-private log record`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("custom", "attr")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("attr", get("custom"))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertEquals(EXPERIMENT_RECORDS, get(EmbCommonAttributes.EMB_EXPERIMENTS))
        }
    }

    @Test
    fun `experiment records are not stamped on private logs`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
        processor.onEmit(log)

        assertFalse(log.attributes.containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
    }

    @Test
    fun `an experiment records attribute value on logs that are not native crashes is erased if set`() {
        val noExperimentsProcessor = createProcessor(metadata = METADATA - EmbCommonAttributes.EMB_EXPERIMENTS)
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoofed")
        }
        noExperimentsProcessor.onEmit(log)

        assertEquals("", log.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    @Test
    fun `a pre-set experiment records value is preserved native crash log`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, DEAD_PROCESS_EXPERIMENT_RECORDS)
        }
        processor.onEmit(log)

        assertEquals(DEAD_PROCESS_EXPERIMENT_RECORDS, log.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    @Test
    fun `existing log id not overridden`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(LogAttributes.LOG_RECORD_UID, "foo")
        }
        processor.onEmit(log)

        assertEquals("foo", log.attributes[LogAttributes.LOG_RECORD_UID])
    }

    @Test
    fun `a session part set by the instrumentation is not replaced by the metadata`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "crashed-session-part")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("crashed-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            // the rest of the metadata is still added
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `a blank session part set by the instrumentation is not replaced by the metadata`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `metadata is added to a log record that sets none of it`() {
        val log = FakeReadWriteLogRecord()
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertEquals("my-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
        }
    }

    @Test
    fun `no metadata is added to a native crash, as it describes a process that has died`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "crashed-session-part")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("crashed-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertFalse(containsKey(SESSION_ATTRIBUTE_NAME))
            assertFalse(containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
            // the log ID is still stamped on it
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `metadata is added to a log record of another type`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.Exit.key, EmbType.System.Exit.value)
        }
        processor.onEmit(log)

        assertEquals("foo", log.attributes[SESSION_ATTRIBUTE_NAME])
    }

    @Test
    fun `onEmit() exports before returning, so a crash log reaches the sink before the process dies`() {
        val log = FakeReadWriteLogRecord()

        processor.onEmit(log)

        // no drain and no waiting: crash teardown persists the payload on the crashing thread
        // straight after the log is emitted, so anything not yet in the sink is lost
        assertEquals(log, logRecordExporter.exportedLogs.single())
    }

    @Test
    fun `forceFlush() flushes the exporter, which is what drains export dispatched off-thread`() {
        val result = runBlocking { processor.forceFlush() }

        assertEquals(OperationResultCode.Success, result)
        assertEquals(1, logRecordExporter.forceFlushCount)
    }

    @Test
    fun `the app's attributes past 100 are dropped and the SDK's attributes are kept`() {
        val appAttributes = (0 until 101).associate { "prop$it" to "value" }
        val log = sdkLog(SeverityNumber.ERROR).apply {
            appAttributes.forEach { setStringAttribute(it.key, it.value) }
            setStringAttribute(ExceptionAttributes.EXCEPTION_TYPE, "IllegalStateException")
        }
        appAttributeKeys.withKeys(appAttributes.keys) { processor.onEmit(log) }

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertEquals(appAttributes - "prop100", filterKeys { it.startsWith("prop") })
            assertEquals("IllegalStateException", get(ExceptionAttributes.EXCEPTION_TYPE))
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
        }
        assertEquals(listOf("error_log" to AppliedLimitType.TruncateAttributes), telemetryService.appliedLimits)
    }

    @Test
    fun `the app's log processors see the record with the limits applied, and what they set shows through`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("long", "v".repeat(2000))
            repeat(100) { setStringAttribute("prop$it", "value") }
        }
        processor.onEmit(log)

        val view = limitedRecords.viewOf(log)
        assertEquals("v".repeat(1021) + "...", view.attributes["long"])
        assertEquals(99, view.attributes.keys.count { it.startsWith("prop") })
        assertEquals(100, log.attributes.keys.count { it.startsWith("prop") })
        assertEquals("foo", view.attributes[SESSION_ATTRIBUTE_NAME])
        assertEquals(view.attributes, view.toLogRecordData().attributes)

        // a key the limits cut, a key they dropped and a new key, as an app's processor would scrub and add them
        view.setStringAttribute("long", "scrubbed")
        view.setStringAttribute("prop99", "back")
        view.setStringAttribute("external", "set")
        view.removeAttribute(SESSION_ATTRIBUTE_NAME)
        val expected = mapOf("long" to "scrubbed", "prop99" to "back", "external" to "set")
        listOf(view.attributes, view.toLogRecordData().attributes).forEach { attributes ->
            assertEquals(expected, attributes.filterKeys { it in expected })
            assertFalse(attributes.containsKey(SESSION_ATTRIBUTE_NAME))
        }
        val other = FakeReadWriteLogRecord()
        assertSame(other, limitedRecords.viewOf(other))
    }

    @Test
    fun `a log emitted while the app's processors see another leaves that one's view in place, and each is released`() {
        val outer = FakeReadWriteLogRecord().apply { repeat(101) { setStringAttribute("prop$it", "value") } }
        val nested = FakeReadWriteLogRecord().apply { repeat(101) { setStringAttribute("prop$it", "value") } }
        val seen = mutableListOf<ReadWriteLogRecord>()
        lateinit var emit: (ReadWriteLogRecord) -> Unit
        var nestedEmitted = false
        val logging = FakeLogRecordProcessor {
            if (!nestedEmitted) {
                nestedEmitted = true
                emit(nested)
            }
        }
        val capturing = FakeLogRecordProcessor { seen.add(it) }
        val chain = listOf(
            processor,
            PrivateTelemetryFilteringLogRecordProcessor(logging, limitedRecords, releasesView = false) { true },
            PrivateTelemetryFilteringLogRecordProcessor(capturing, limitedRecords, releasesView = true) { true },
        )
        emit = { log -> chain.forEach { it.onEmit(log, Context.current()) } }
        emit(outer)

        assertEquals(2, seen.size)
        seen.forEach { view -> assertEquals(100, view.attributes.keys.count { it.startsWith("prop") }) }
        assertSame(outer, limitedRecords.viewOf(outer))
        assertSame(nested, limitedRecords.viewOf(nested))
    }

    @Test
    fun `non-string values keep their type unless their payload string is over the limit`() {
        val bytes = byteArrayOf(1, 2)
        val longList = List(300) { "abcde" }
        val log = FakeReadWriteLogRecord().apply {
            setByteArrayAttribute("bytes", bytes)
            setLongAttribute("long", 5L)
            setBooleanAttribute("bool", true)
            setStringListAttribute("list", listOf("a", "b"))
            setStringListAttribute("longList", longList)
        }
        processor.onEmit(log)

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertEquals(5L, get("long"))
            assertEquals(true, get("bool"))
            assertEquals(listOf("a", "b"), get("list"))
            assertSame(bytes, get("bytes"))
            assertEquals(longList.toString().take(1021) + "...", get("longList"))
        }
        assertEquals(listOf("log_attribute_value" to AppliedLimitType.TruncateString), telemetryService.appliedLimits)
    }

    @Test
    fun `keys that collide after truncation keep the last value and are reported`() {
        val prefix = "k".repeat(200)
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("${prefix}1", "first")
            setStringAttribute("${prefix}2", "second")
        }
        processor.onEmit(log)

        assertEquals("second", logRecordExporter.exportedLogs.single().attributes[prefix.take(125) + "..."])
        assertTrue(telemetryService.appliedLimits.contains("log_attribute_key" to AppliedLimitType.Drop))

        val cutFirst = FakeReadWriteLogRecord().apply {
            setStringAttribute(prefix, "first")
            setStringAttribute(prefix.take(125) + "...", "second")
        }
        processor.onEmit(cutFirst)
        assertEquals("second", logRecordExporter.exportedLogs.last().attributes[prefix.take(125) + "..."])

        // a key dropped past 100 does not come back when a kept key is cut to its name
        val droppedLater = FakeReadWriteLogRecord().apply {
            setStringAttribute(prefix, "kept")
            repeat(99) { setStringAttribute("prop$it", "value") }
            setStringAttribute(prefix.take(125) + "...", "dropped")
        }
        processor.onEmit(droppedLater)
        assertEquals("kept", logRecordExporter.exportedLogs.last().attributes[prefix.take(125) + "..."])
    }

    @Test
    fun `a failure while limiting the app's attributes drops them and keeps the record`() {
        val throwingTelemetry = object : InternalTelemetryService by telemetryService {
            override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
                check(limitType != AppliedLimitType.TruncateAttributes)
            }
        }
        val failingProcessor = createProcessor(telemetry = throwingTelemetry)
        val appAttributes = (0 until 101).associate { "prop$it" to "value" }
        val log = sdkLog().apply {
            appAttributes.forEach { setStringAttribute(it.key, it.value) }
            setStringAttribute(ExceptionAttributes.EXCEPTION_TYPE, "IllegalStateException")
        }
        appAttributeKeys.withKeys(appAttributes.keys) { failingProcessor.onEmit(log, Context.current()) }

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertTrue(keys.none { it.startsWith("prop") })
            assertEquals("IllegalStateException", get(ExceptionAttributes.EXCEPTION_TYPE))
        }
        assertEquals("SafeDataCaptureFail", errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `a failure after some of the app's attributes were cut sends none of them`() {
        var truncations = 0
        val throwingTelemetry = object : InternalTelemetryService by telemetryService {
            override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
                check(limitType != AppliedLimitType.TruncateString || ++truncations < 2)
            }
        }
        val failingProcessor = createProcessor(telemetry = throwingTelemetry)
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("a".repeat(200), "first")
            setStringAttribute("b".repeat(200), "second")
        }
        failingProcessor.onEmit(log, Context.current())

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertTrue(keys.none { it.startsWith("a") || it.startsWith("b") })
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `the SDK's attributes past 300 are dropped, metadata last, and reported`() {
        val log = sdkLog().apply {
            repeat(299) { setStringAttribute("sdk$it", "value") }
        }
        appAttributeKeys.withKeys(emptySet()) { processor.onEmit(log) }

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertEquals(300, size)
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
            assertNull(get(SESSION_ATTRIBUTE_NAME))
        }
        assertEquals(listOf("log_attribute" to AppliedLimitType.Drop), telemetryService.appliedLimits)

        // the SDK's experiments replace a value already counted, so they need no room of their own
        val spoofed = sdkLog().apply {
            repeat(298) { setStringAttribute("sdk$it", "value") }
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoofed")
        }
        appAttributeKeys.withKeys(emptySet()) { processor.onEmit(spoofed) }
        with(logRecordExporter.exportedLogs.last().attributes) {
            assertEquals(300, size)
            assertEquals(EXPERIMENT_RECORDS, get(EmbCommonAttributes.EMB_EXPERIMENTS))
        }
    }

    @Test
    fun `where the limits cannot be read, the record is sent without the SDK's metadata or its stack trace`() {
        val failingLimits = object : OtelLimitsConfig by OtelLimitsConfigImpl {
            override fun getMaxSystemAttributeCount(): Int = error("system count")
            override fun getMaxStacktraceLength(): Int = error("stack trace length")
        }
        val failingProcessor = createProcessor(limits = failingLimits)
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("custom", "attr")
            setStringAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE, "at com.example.Frame.method(Frame.kt:1)")
        }
        failingProcessor.onEmit(log, Context.current())

        assertEquals(mapOf("custom" to "attr"), logRecordExporter.exportedLogs.single().attributes)
        assertTrue(errorHandler.sdkErrorMessages.isNotEmpty())
        assertTrue(errorHandler.sdkErrorMessages.all { it.msg == "SafeDataCaptureFail" })
    }

    @Test
    fun `a stack trace is cut at 32768 characters by line, whoever set it`() {
        val stacktrace = (0 until 2000).joinToString("\n") { "at com.example.Frame.method$it(Frame.kt:$it)" }
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE, stacktrace)
        }
        processor.onEmit(log)

        val sent =
            checkNotNull(logRecordExporter.exportedLogs.single().attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals(stacktrace.substring(0, stacktrace.lastIndexOf('\n', 32768)), sent)
        assertEquals(listOf("log_attribute_value" to AppliedLimitType.TruncateString), telemetryService.appliedLimits)
    }

    @Test
    fun `without an app ID no limit applies`() {
        val unlimited = createProcessor(bypassLimits = true)
        val log = FakeReadWriteLogRecord().apply {
            repeat(150) { setStringAttribute("o".repeat(200) + it, "w".repeat(2000)) }
            setStringAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE, "s".repeat(40_000))
        }
        unlimited.onEmit(log, Context.current())

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertEquals(150, keys.count { it.startsWith("o") && it.length > 200 })
            assertEquals(40_000, get(ExceptionAttributes.EXCEPTION_STACKTRACE).toString().length)
        }
        assertTrue(telemetryService.appliedLimits.isEmpty())

        // a record at OpenTelemetry's own limit goes out as that limit left it, without the metadata it refused
        val record = FakeReadWriteLogRecord().apply { repeat(400) { setStringAttribute("prop$it", "value") } }
        val full = object : ReadWriteLogRecord by record {
            override fun setStringAttribute(key: String, value: String) {
                if (key in record.attributes || record.attributes.size < 400) {
                    record.setStringAttribute(key, value)
                }
            }
        }
        unlimited.onEmit(full, Context.current())
        assertSame(full, logRecordExporter.exportedLogs.last())
        assertEquals(400, logRecordExporter.exportedLogs.last().attributes.size)
    }

    @Test
    fun `logs whose attributes pass 100 are reported by severity`() {
        listOf(SeverityNumber.WARN, SeverityNumber.FATAL, null).forEach { severity ->
            val log = FakeReadWriteLogRecord(severityNumber = severity).apply {
                repeat(101) { setStringAttribute("prop$it", "value") }
            }
            processor.onEmit(log)
        }
        assertEquals(
            listOf("warning_log", "error_log", "info_log").map { it to AppliedLimitType.TruncateAttributes },
            telemetryService.appliedLimits,
        )
    }

    @Test
    fun `an SDK marker the limits dropped decides neither the log's metadata nor who sees it`() {
        val crash = FakeReadWriteLogRecord().apply {
            repeat(100) { setStringAttribute("prop$it", "value") }
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        }
        processor.onEmit(crash)
        assertEquals("foo", logRecordExporter.exportedLogs.last().attributes[SESSION_ATTRIBUTE_NAME])

        val private = FakeReadWriteLogRecord(body = "dropped private").apply {
            repeat(100) { setStringAttribute("prop$it", "value") }
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
        val appProcessor = FakeLogRecordProcessor()
        processor.onEmit(private)
        PrivateTelemetryFilteringLogRecordProcessor(appProcessor, limitedRecords, releasesView = true) { true }
            .onEmit(private, Context.current())
        with(logRecordExporter.exportedLogs.last().attributes) {
            assertFalse(containsKey(PrivateSpan.key))
            assertEquals(EXPERIMENT_RECORDS, get(EmbCommonAttributes.EMB_EXPERIMENTS))
        }
        assertEquals(listOf("dropped private"), appProcessor.processedLogBodies)
    }

    @Test
    fun `an SDK log emitted while another is emitted leaves the outer log's app keys in place`() {
        val appAttributes = (0 until 101).associate { "prop$it" to "value" }
        val outer = sdkLog().apply { appAttributes.forEach { setStringAttribute(it.key, it.value) } }
        appAttributeKeys.withKeys(appAttributes.keys) {
            appAttributeKeys.withKeys(emptySet()) { processor.onEmit(sdkLog()) }
            processor.onEmit(outer)
        }

        assertEquals(100, logRecordExporter.exportedLogs.last().attributes.keys.count { it.startsWith("prop") })
    }

    @Test
    fun `a log from another logger, or from one sharing the SDK's name once the SDK's log is handled, takes the app's limits`() {
        val log = FakeReadWriteLogRecord().apply {
            repeat(101) { setStringAttribute("prop$it", "value") }
        }
        appAttributeKeys.withKeys(emptySet()) { processor.onEmit(log) }
        assertEquals(100, logRecordExporter.exportedLogs.single().attributes.keys.count { it.startsWith("prop") })

        // as an app's own log processor would emit one while the SDK's log is still being emitted
        val sharingName = sdkLog().apply { repeat(101) { setStringAttribute("prop$it", "value") } }
        appAttributeKeys.withKeys(emptySet()) {
            processor.onEmit(sdkLog())
            processor.onEmit(sharingName)
        }
        assertEquals(100, logRecordExporter.exportedLogs.last().attributes.keys.count { it.startsWith("prop") })
    }

    @Test
    fun `metadata is the SDK's when the app's copy of it is dropped or cut`() {
        val noExperimentsProcessor = createProcessor(metadata = METADATA - EmbCommonAttributes.EMB_EXPERIMENTS)
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "s".repeat(2000))
            repeat(99) { setStringAttribute("prop$it", "value") }
            setStringAttribute(LogAttributes.LOG_RECORD_UID, "app-uid")
            setStringAttribute(SESSION_ATTRIBUTE_NAME, "app-session")
        }
        noExperimentsProcessor.onEmit(log, Context.current())

        with(logRecordExporter.exportedLogs.single().attributes) {
            assertEquals("", get(EmbCommonAttributes.EMB_EXPERIMENTS))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
            assertFalse(get(LogAttributes.LOG_RECORD_UID) == "app-uid")
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
        }
    }

    @Test
    fun `a stack trace of another type is cut as its payload string`() {
        val frames = List(2000) { "at com.example.Frame.method$it(Frame.kt:$it)" }
        val log = FakeReadWriteLogRecord().apply {
            setStringListAttribute(ExceptionAttributes.EXCEPTION_STACKTRACE, frames)
        }
        processor.onEmit(log)

        val sent = logRecordExporter.exportedLogs.single().attributes[ExceptionAttributes.EXCEPTION_STACKTRACE]
        assertTrue(sent is String && sent.length <= 32768 && frames.toString().startsWith(sent))
    }

    private fun createProcessor(
        metadata: Map<String, String> = METADATA,
        limits: OtelLimitsConfig = OtelLimitsConfigImpl,
        telemetry: InternalTelemetryService = telemetryService,
        bypassLimits: Boolean = false,
    ) = EmbraceLogRecordProcessor(
        uuidSource = TestUuidSource(),
        metadataProvider = { metadata },
        logRecordExporter = logRecordExporter,
        limiter = LogAttributeLimiter(limits, telemetry),
        appAttributeKeys = appAttributeKeys,
        sdkLoggerName = "sdk",
        bypassLimits = { bypassLimits },
        errorHandler = errorHandler,
        limitedRecords = limitedRecords,
    )

    private fun sdkLog(severityNumber: SeverityNumber? = null) = FakeReadWriteLogRecord(
        instrumentationScopeInfo = FakeInstrumentationScopeInfo(name = "sdk"),
        severityNumber = severityNumber,
    )

    private fun EmbraceLogRecordProcessor.onEmit(log: FakeReadWriteLogRecord) =
        onEmit(log, Context.current())

    private companion object {
        const val SESSION_ATTRIBUTE_NAME = "session-attr"
        const val EXPERIMENT_RECORDS = "e:checkout-flow:variant-a:1000;f:dark-mode::2000"
        const val DEAD_PROCESS_EXPERIMENT_RECORDS = "e:dead-exp:variant-z:500"
        val METADATA = mapOf(
            SESSION_ATTRIBUTE_NAME to "foo",
            EmbSessionAttributes.EMB_SESSION_PART_ID to "my-session-part",
            EmbCommonAttributes.EMB_EXPERIMENTS to EXPERIMENT_RECORDS,
        )
    }
}
