package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.FakeStateSnapshotSource
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.OtelSpanStartArgs
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference

/**
 * Runs spans through the SDK's real OpenTelemetry pipeline, with an app span processor and exporter beside Embrace's own.
 */
internal class StateSpanPipelineTest {

    private val clock = FakeClock(currentTime = 3_000)
    private val otelClock = FakeOtelKotlinClock(clock)
    private val source = FakeStateSnapshotSource()
    private val spanRepository = SpanRepository(FakeErrorHandler())
    private val appExporter = FakeSpanExporter()
    private lateinit var appProcessor: RecordingProcessor
    private lateinit var factory: EmbraceSpanFactoryImpl
    private lateinit var sdk: OtelSdkWrapper

    @Test
    fun `seq attribute visible in app processor onStart`() {
        build()
        source.record(500, network("wifi"))
        val span = startSpan()

        assertEquals(1L, appProcessor.startAttributes.single()[StateAttributeKeys.SEQ])
        assertEquals("1", span.snapshot()?.attribute(StateAttributeKeys.SEQ))
    }

    @Test
    fun `span from before the first change gets only end_seq`() {
        build()
        val span = startSpan()
        source.record(3_100, network("wifi"))
        clock.tick(200)
        span.stop()

        val stored = storedSpan()
        assertNull(stored.attribute(StateAttributeKeys.SEQ))
        assertEquals("1", stored.attribute(StateAttributeKeys.END_SEQ))
        assertNull(appProcessor.startAttributes.single()[StateAttributeKeys.SEQ])
    }

    @Test
    fun `no end number when nothing changed`() {
        build()
        source.record(500, network("wifi"))
        startSpan().stop()

        val stored = storedSpan()
        assertEquals("1", stored.attribute(StateAttributeKeys.SEQ))
        assertNull(stored.attribute(StateAttributeKeys.END_SEQ))
    }

    @Test
    fun `explicit start and end times select historical snapshots`() {
        build()
        source.record(500, network("wifi"))
        source.record(1_500, network("none"))
        source.record(2_500, network("cellular"))
        val span = startSpan(startTimeMs = 1_000)
        span.stop(endTimeMs = 2_000)

        val stored = storedSpan()
        assertEquals("1", stored.attribute(StateAttributeKeys.SEQ))
        assertEquals("2", stored.attribute(StateAttributeKeys.END_SEQ))
        val exported = appExporter.exportedSpans.single().attributes
        assertEquals(1L, exported[StateAttributeKeys.SEQ])
        assertEquals(2L, exported[StateAttributeKeys.END_SEQ])
    }

    @Test
    fun `start time equal to a change time resolves to that change`() {
        build()
        source.record(1_000, network("wifi"))
        startSpan(startTimeMs = 1_000)

        assertEquals(1L, appProcessor.startAttributes.single()[StateAttributeKeys.SEQ])
    }

    @Test
    fun `start older than retained snapshots disables linking`() {
        build()
        source.record(2_500, network("wifi"))
        source.forgottenBeforeMs = 2_000
        val span = startSpan(startTimeMs = 1_000)
        span.stop()

        val stored = storedSpan()
        assertNull(stored.attribute(StateAttributeKeys.SEQ))
        assertNull(stored.attribute(StateAttributeKeys.END_SEQ))
    }

    @Test
    fun `end older than retained snapshots omits end_seq`() {
        build()
        source.record(500, network("wifi"))
        val span = startSpan()
        source.record(3_100, network("none"))
        source.forgottenBeforeMs = 3_200
        span.stop(endTimeMs = 3_150)

        assertNull(storedSpan().attribute(StateAttributeKeys.END_SEQ))
    }

    @Test
    fun `stopped span snapshot carries both numbers`() {
        build()
        source.record(500, network("wifi"))
        val span = startSpan()
        source.record(3_100, network("none"))
        clock.tick(200)
        span.stop()

        val snapshot = checkNotNull(span.snapshot())
        assertEquals("1", snapshot.attribute(StateAttributeKeys.SEQ))
        assertEquals("2", snapshot.attribute(StateAttributeKeys.END_SEQ))
    }

    @Test
    fun `verbose attributes exported to the app but absent from the stored span`() {
        build(rendering = "verbose")
        source.record(500, network("wifi"), StateEntry("screen", "Main", true))
        val span = startSpan()
        source.record(3_100, network("none"))
        clock.tick(200)
        span.stop()

        val stored = storedSpan()
        assertEquals("1", stored.attribute(StateAttributeKeys.SEQ))
        assertEquals("2", stored.attribute(StateAttributeKeys.END_SEQ))
        assertTrue(stored.attributes.orEmpty().none { it.key.orEmpty().startsWith(StateAttributeKeys.VALUE_PREFIX) })
        assertTrue(stored.attributes.orEmpty().none { it.key.orEmpty().startsWith(StateAttributeKeys.END_VALUE_PREFIX) })

        val exported = appExporter.exportedSpans.single().attributes
        assertEquals("wifi", exported[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertEquals("system", exported[StateAttributeKeys.VALUE_TYPE_PREFIX + "screen"])
        assertEquals("Main", exported[StateAttributeKeys.VALUE_PREFIX + "screen"])
        assertEquals("none", exported[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        assertNull(exported[StateAttributeKeys.END_VALUE_PREFIX + "screen"])
    }

    @Test
    fun `association exports seq attributes without values`() {
        build(appLogExporter = true)
        source.record(500, network("wifi"))
        val span = startSpan()
        source.record(3_100, network("none"))
        clock.tick(200)
        span.stop()

        val exported = appExporter.exportedSpans.single().attributes
        assertEquals(1L, exported[StateAttributeKeys.SEQ])
        assertEquals(2L, exported[StateAttributeKeys.END_SEQ])
        assertTrue(exported.keys.none { it.startsWith(StateAttributeKeys.VALUE_PREFIX) })
        assertTrue(appProcessor.ended?.attributes.orEmpty().keys.none { it.startsWith(StateAttributeKeys.VALUE_PREFIX) })
    }

    @Test
    fun `kept start wrapper reports end values after stop`() {
        build(rendering = "verbose")
        source.record(500, network("wifi"))
        val span = startSpan()
        val kept = checkNotNull(appProcessor.started)
        assertEquals("wifi", kept.attributes[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertNull(kept.attributes[StateAttributeKeys.END_VALUE_PREFIX + "network"])

        source.record(3_100, network("none"))
        clock.tick(200)
        span.stop()

        assertEquals("none", kept.attributes[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        assertEquals(2L, kept.attributes[StateAttributeKeys.END_SEQ])
        val copy: SpanData = kept.toSpanData()
        assertEquals("wifi", copy.attributes[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertEquals("none", copy.attributes[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        assertEquals("none", appProcessor.endingAttributes.single()[StateAttributeKeys.END_VALUE_PREFIX + "network"])
        assertEquals("none", appProcessor.ended?.attributes?.get(StateAttributeKeys.END_VALUE_PREFIX + "network"))
        assertEquals("none", appProcessor.ended?.toSpanData()?.attributes?.get(StateAttributeKeys.END_VALUE_PREFIX + "network"))
    }

    @Test
    fun `processor wrapper rejects reserved keys on all setters in verbose`() {
        assertEverySetterRefused("verbose")
    }

    @Test
    fun `processor wrapper rejects reserved keys on all setters in association`() {
        assertEverySetterRefused("association")
    }

    @Test
    fun `addAttribute rejects reserved keys`() {
        build()
        val span = startSpan()
        assertFalse(span.addAttribute(StateAttributeKeys.STEM + "mine", "value"))
        assertFalse(span.addAttribute(StateAttributeKeys.SEQ, "99"))
        assertTrue(span.addAttribute("own.key", "value"))
        span.stop()

        val stored = storedSpan()
        assertNull(stored.attribute(StateAttributeKeys.STEM + "mine"))
        assertNull(stored.attribute(StateAttributeKeys.SEQ))
        assertEquals("value", stored.attribute("own.key"))
    }

    @Test
    fun `running span retains verbose values`() {
        build(rendering = "verbose", keepSpans = false)
        source.record(500, network("wifi"))
        val span = startSpan()
        val values = checkNotNull(appProcessor.startValues)

        assertFalse(isCollected(values))
        assertTrue(span.isRecording)
    }

    @Test
    fun `discard releases verbose values`() {
        build(rendering = "verbose", keepSpans = false)
        source.record(500, network("wifi"))
        val span = startSpan()
        val values = checkNotNull(appProcessor.startValues)
        span.discard()

        assertTrue(isCollected(values))
    }

    @Test
    fun `stop releases the SDK's hold on verbose values`() {
        build(rendering = "verbose", keepSpans = false)
        source.record(500, network("wifi"))
        val span = startSpan()
        val values = checkNotNull(appProcessor.startValues)
        span.stop()

        assertTrue(isCollected(values))
    }

    @Test
    fun `resource process identifier overrides an app value`() {
        build(resourceAttributes = mapOf(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER to "app-value", "app.key" to "app"))
        startSpan().stop()

        val resource = appExporter.exportedSpans.single().resource.attributes
        assertEquals(PROCESS_ID, resource[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
        assertEquals("app", resource["app.key"])
    }

    @Test
    fun `without state capture the app keeps its resource value and spans are untouched`() {
        build(stateCapture = false, resourceAttributes = mapOf(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER to "app-value"))
        source.record(500, network("wifi"))
        val span = startSpan()
        assertTrue(span.addAttribute(StateAttributeKeys.STEM + "mine", "value"))
        span.stop()

        assertEquals("app-value", appExporter.exportedSpans.single().resource.attributes[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
        assertNull(storedSpan().attribute(StateAttributeKeys.SEQ))
        assertEquals("value", storedSpan().attribute(StateAttributeKeys.STEM + "mine"))
        assertEquals(0, source.currentReads)
    }

    private fun build(
        rendering: String? = null,
        appLogExporter: Boolean = false,
        stateCapture: Boolean = true,
        keepSpans: Boolean = true,
        resourceAttributes: Map<String, String> = emptyMap(),
        write: (ReadWriteSpan) -> Unit = {},
    ) {
        appProcessor = RecordingProcessor(keepSpans, write)
        val external = ExternalOtelConfig().apply {
            addSpanProcessor(appProcessor)
            addSpanExporter(appExporter)
            if (appLogExporter) {
                addLogExporter(FakeLogRecordExporter())
            }
            resourceAttributes.forEach { (key, value) -> setResourceAttribute(key, value) }
        }
        val stateConfig = if (stateCapture) StateOtelConfig(source, rendering, external) else null
        val config = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = LogSinkImpl(FakeErrorHandler()),
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "2.5.1",
            packageName = "com.test.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            processIdentifierProvider = { PROCESS_ID },
            externalExportDispatcher = immediateExportDispatcher(),
            externalConfig = external,
            clock = clock,
            stateConfig = stateConfig,
        )
        sdk = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = config,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = FakeErrorHandler(),
            useKotlinSdk = true,
        )
        val telemetryService = FakeInternalTelemetryService()
        factory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = telemetryService),
            telemetryService = telemetryService,
            errorHandler = FakeErrorHandler(),
            stateConfig = stateConfig,
        )
    }

    private fun startSpan(startTimeMs: Long? = null): EmbraceSdkSpan {
        val span = factory.create(
            OtelSpanStartArgs(
                name = "test-span",
                type = EmbType.Performance.Default,
                internal = false,
                private = false,
                tracer = sdk.sdkTracer,
                openTelemetry = sdk.openTelemetryKotlin,
            ),
        )
        assertTrue(span.start(startTimeMs))
        return span
    }

    private fun storedSpan(): Span = spanRepository.completedOtelSpans().last()

    private fun Span.attribute(key: String): String? = attributes?.lastOrNull { it.key == key }?.data

    private fun network(value: String) = StateEntry("network", value, false)

    private fun isCollected(reference: WeakReference<*>): Boolean {
        repeat(GC_ATTEMPTS) {
            System.gc()
            if (reference.get() == null) {
                return true
            }
            Thread.sleep(GC_PAUSE_MS)
        }
        return false
    }

    private fun assertEverySetterRefused(rendering: String) {
        build(rendering = rendering, write = ::writeEverySetter)
        source.record(500, network("wifi"))
        val span = startSpan()
        source.record(3_100, network("none"))
        clock.tick(200)
        span.stop()

        val exported = appExporter.exportedSpans.single().attributes
        val stored = storedSpan()
        assertEquals("kept", exported["own.key"])
        assertEquals(1L, exported[StateAttributeKeys.SEQ])
        assertEquals(2L, exported[StateAttributeKeys.END_SEQ])
        WRITTEN_KEYS.forEach { key ->
            assertFalse(key, exported.containsKey(key))
            assertNull(key, stored.attribute(key))
        }
        assertFalse(exported[StateAttributeKeys.VALUE_PREFIX + "network"] == "spoofed")
        assertNull(stored.attribute(StateAttributeKeys.VALUE_PREFIX + "network"))
        assertEquals("1", stored.attribute(StateAttributeKeys.SEQ))
        assertEquals("2", stored.attribute(StateAttributeKeys.END_SEQ))
    }

    private fun writeEverySetter(span: ReadWriteSpan) {
        span.setStringAttribute("own.key", "kept")
        span.setStringAttribute(StateAttributeKeys.STEM + "string", "value")
        span.setBooleanAttribute(StateAttributeKeys.STEM + "boolean", true)
        span.setLongAttribute(StateAttributeKeys.SEQ, 99)
        span.setLongAttribute(StateAttributeKeys.END_SEQ, 99)
        span.setDoubleAttribute(StateAttributeKeys.STEM + "double", 1.5)
        span.setStringListAttribute(StateAttributeKeys.STEM + "strings", listOf("a"))
        span.setBooleanListAttribute(StateAttributeKeys.STEM + "booleans", listOf(true))
        span.setLongListAttribute(StateAttributeKeys.STEM + "longs", listOf(1L))
        span.setDoubleListAttribute(StateAttributeKeys.STEM + "doubles", listOf(1.0))
        span.setByteArrayAttribute(StateAttributeKeys.STEM + "bytes", byteArrayOf(1))
        span.setAnyValueAttribute(StateAttributeKeys.VALUE_PREFIX + "network", AnyValue.StringValue("spoofed"))
    }

    /**
     * An app span processor that records what it was handed and, unless told not to, keeps the spans themselves.
     */
    private class RecordingProcessor(
        private val keepSpans: Boolean,
        private val write: (ReadWriteSpan) -> Unit,
    ) : SpanProcessor {

        val startAttributes = mutableListOf<Map<String, Any>>()
        val endingAttributes = mutableListOf<Map<String, Any>>()
        var started: ReadWriteSpan? = null
        var ended: ReadableSpan? = null
        var startValues: WeakReference<StateSpanValues>? = null

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            startAttributes += span.attributes.toMap()
            write(span)
            parentContext.get(StateContextKeys.SPAN_STATE)?.let { startValues = WeakReference(it) }
            if (keepSpans) {
                started = span
            }
        }

        override fun onEnding(span: ReadWriteSpan) {
            write(span)
            endingAttributes += span.attributes.toMap()
        }

        override fun onEnd(span: ReadableSpan) {
            if (keepSpans) {
                ended = span
            }
        }

        override fun isStartRequired(): Boolean = true

        override fun isEndRequired(): Boolean = true

        override fun isOnEndingRequired(): Boolean = true

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private companion object {
        const val PROCESS_ID = "process-id"
        const val GC_ATTEMPTS = 20
        const val GC_PAUSE_MS = 10L

        val WRITTEN_KEYS = listOf(
            StateAttributeKeys.STEM + "string",
            StateAttributeKeys.STEM + "boolean",
            StateAttributeKeys.STEM + "double",
            StateAttributeKeys.STEM + "strings",
            StateAttributeKeys.STEM + "booleans",
            StateAttributeKeys.STEM + "longs",
            StateAttributeKeys.STEM + "doubles",
            StateAttributeKeys.STEM + "bytes",
        )
    }
}
