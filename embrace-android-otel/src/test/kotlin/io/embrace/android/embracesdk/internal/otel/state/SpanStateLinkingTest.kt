package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.spans.EmbraceSpan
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

/**
 * A span's link to the changes of state, on a real tracing pipeline and with a real recorder of state.
 */
internal class SpanStateLinkingTest {

    private val clock = FakeClock(currentTime = START_MS)
    private val spanRepository = SpanRepository(FakeErrorHandler())
    private val telemetry = FakeInternalTelemetryService()
    private val recorder = StateRecorder(
        clock = clock,
        processIdentifier = { "process" },
        telemetry = telemetry,
        replay = null,
        globalChangeLimit = StateRecorder.GLOBAL_CHANGE_LIMIT,
    )
    private val network =
        StateDeclaration("network", changeLimit = 1000, attributeKeys = emptyList(), hostedReports = null)
    private val screen =
        StateDeclaration("screen", changeLimit = 1000, attributeKeys = emptyList(), hostedReports = null)
    private val appExporter = FakeSpanExporter()
    private val appProcessor = RecordingSpanProcessor()

    @Test
    fun `starting ahead of the first change leaves the start number off and a later change still sets the end number`() {
        val spanService = pipeline()
        val span = spanService.startSpan("span")
        change(network, "wifi")
        span.stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertFalse(containsKey(StateAttributes.SEQUENCE))
            assertEquals(1L, get(StateAttributes.END_SEQUENCE))
        }
    }

    @Test
    fun `a span has the latest change number as of its start and no end number if nothing changed`() {
        val spanService = pipeline()
        change(network, "wifi")
        change(network, "none")
        spanService.startSpan("span").stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertEquals(2L, get(StateAttributes.SEQUENCE))
            assertFalse(containsKey(StateAttributes.END_SEQUENCE))
        }
    }

    @Test
    fun `the stored copy carries both numbers as text`() {
        val spanService = pipeline()
        change(network, "wifi")
        val span = spanService.startSpan("span")
        change(network, "none")
        span.stop()

        val stored = spanRepository.completedOtelSpans().single()
        assertEquals("1", stored.attribute(StateAttributes.SEQUENCE))
        assertEquals("2", stored.attribute(StateAttributes.END_SEQUENCE))
    }

    @Test
    fun `a running span's copy carries its start number`() {
        val spanService = pipeline()
        change(network, "wifi")
        val span = spanService.startSpan("span")

        assertEquals("1", checkNotNull(span.snapshot()).attribute(StateAttributes.SEQUENCE))
    }

    @Test
    fun `the start number is already set when an app processor's onStart runs`() {
        val spanService = pipeline()
        change(network, "wifi")
        spanService.startSpan("span")

        assertEquals(1L, appProcessor.attributesAtStart.single()[StateAttributes.SEQUENCE])
    }

    @Test
    fun `a span whose start is backdated links to the change in force at that time`() {
        val spanService = pipeline()
        change(network, "wifi")
        clock.tick(10)
        val between = clock.now()
        clock.tick(10)
        change(network, "none")
        clock.tick(10)
        change(network, "wifi")

        spanService.startSpan("span", startTimeMs = between).stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertEquals(1L, get(StateAttributes.SEQUENCE))
            assertEquals(3L, get(StateAttributes.END_SEQUENCE))
        }
    }

    @Test
    fun `a span that is recorded only when already complete gets both numbers from its own times`() {
        val spanService = pipeline()
        change(network, "wifi")
        clock.tick(10)
        val start = clock.now()
        clock.tick(10)
        change(network, "none")
        clock.tick(10)
        val end = clock.now()
        clock.tick(10)
        change(network, "wifi")

        spanService.recordCompletedSpan("span", startTimeMs = start, endTimeMs = end)

        with(appExporter.exportedSpans.single().attributes) {
            assertEquals(1L, get(StateAttributes.SEQUENCE))
            assertEquals(2L, get(StateAttributes.END_SEQUENCE))
        }
    }

    @Test
    fun `a time equal to a change's time counts as later than the change`() {
        val spanService = pipeline()
        change(network, "wifi")
        change(network, "none")

        spanService.startSpan("span", startTimeMs = clock.now()).stop()

        assertEquals(2L, appExporter.exportedSpans.single().attributes[StateAttributes.SEQUENCE])
    }

    @Test
    fun `a span whose start is no longer known is not linked at its start or at its end`() {
        val spanService = pipeline()
        val longAgo = clock.now()
        clock.tick(10)
        repeat(70) { index ->
            change(network, "value-$index")
            clock.tick(1)
        }

        spanService.startSpan("span", startTimeMs = longAgo).stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertFalse(containsKey(StateAttributes.SEQUENCE))
            assertFalse(containsKey(StateAttributes.END_SEQUENCE))
        }
    }

    @Test
    fun `an attribute under the stem is refused by the span's own call and nothing is counted`() {
        val spanService = pipeline()
        change(network, "wifi")
        val span = spanService.startSpan("span")

        assertFalse(span.addAttribute(StateAttributes.SEQUENCE, "99"))
        assertFalse(span.addAttribute(StateAttributes.STEM + "anything", "value"))
        assertTrue(span.addAttribute("emb.state.network", "kept"))
        span.stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertEquals(1L, get(StateAttributes.SEQUENCE))
            assertFalse(containsKey(StateAttributes.STEM + "anything"))
            assertEquals("kept", get("emb.state.network"))
        }
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a span is not linked and the stem is open where state is not journaled`() {
        val spanService = pipeline(journaled = false)
        change(network, "wifi")
        val span = spanService.startSpan("span")

        assertTrue(span.addAttribute(StateAttributes.STEM + "anything", "value"))
        span.stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertFalse(containsKey(StateAttributes.SEQUENCE))
            assertEquals("value", get(StateAttributes.STEM + "anything"))
        }
    }

    @Test
    fun `whatever an app's processor writes under the stem is dropped, as the span starts and as it is ending`() {
        val forged = StateAttributes.STEM + "forged"
        val writes: List<ReadWriteSpan.(String) -> Unit> = listOf(
            { setBooleanAttribute(it, true) },
            { setStringAttribute(it, "text") },
            { setLongAttribute(it, 7L) },
            { setDoubleAttribute(it, 1.0) },
            { setBooleanListAttribute(it, listOf(true)) },
            { setStringListAttribute(it, listOf("text")) },
            { setLongListAttribute(it, listOf(7L)) },
            { setDoubleListAttribute(it, listOf(1.0)) },
            { setByteArrayAttribute(it, byteArrayOf(1)) },
            { setAnyValueAttribute(it, AnyValue.StringValue("any")) },
        )
        val writeEachWay: (ReadWriteSpan) -> Unit = { span ->
            writes.forEachIndexed { index, write ->
                span.write(forged + index)
                span.write(StateAttributes.SEQUENCE)
                span.write(StateAttributes.END_SEQUENCE)
            }
            span.setStringAttribute("own-" + span.attributes.size, "written")
        }
        appProcessor.onStartAction = writeEachWay
        appProcessor.onEndingAction = writeEachWay
        val spanService = pipeline()
        change(network, "wifi")
        val span = spanService.startSpan("span")
        change(network, "none")
        span.stop()

        with(appExporter.exportedSpans.single().attributes) {
            assertTrue(keys.none { it.startsWith(forged) })
            assertEquals(1L, get(StateAttributes.SEQUENCE))
            assertEquals(2L, get(StateAttributes.END_SEQUENCE))
            // the processor's other writes went to the real span, at the start and as it was ending
            assertEquals(2, keys.count { it.startsWith("own-") })
        }
    }

    @Test
    fun `where only the numbers are shown an app's receivers get no values and an ended span is the sdk's own`() {
        val spanService = pipeline(rendering = "association")
        change(network, "wifi")
        val span = spanService.startSpan("span")
        change(network, "none")
        span.stop()

        val shown = appProcessor.attributesAtStart + appProcessor.attributesAtEnd +
            appExporter.exportedSpans.map(SpanData::attributes)
        assertTrue(shown.none { attributes -> attributes.keys.any { it.startsWith(StateAttributes.VALUE_PREFIX) } })
        assertFalse(appProcessor.handedAtEnd.single() is ReadableSpanWithState)
    }

    @Test
    fun `verbose export adds start values for all states and end values only for changed ones`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        change(screen, "home", generated = true)
        val span = spanService.startSpan("span")
        change(screen, "cart")
        change(network, "none")
        change(network, "wifi")
        span.stop()

        assertEquals(
            mapOf<String, Any>(
                StateAttributes.SEQUENCE to 2L,
                StateAttributes.END_SEQUENCE to 5L,
                StateAttributes.VALUE_PREFIX + "network" to "wifi",
                StateAttributes.VALUE_TYPE_PREFIX + "screen" to "system",
                StateAttributes.VALUE_PREFIX + "screen" to "home",
                StateAttributes.END_VALUE_PREFIX + "screen" to "cart",
            ),
            appExporter.exportedSpans.single().attributes.filterKeys { it.startsWith(StateAttributes.STEM) },
        )
    }

    @Test
    fun `the values are never in the stored copy`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        val span = spanService.startSpan("span")
        change(network, "none")
        val running = checkNotNull(span.snapshot())
        span.stop()

        val stored = spanRepository.completedOtelSpans().single()
        listOf(running, stored).forEach { copy ->
            assertTrue(copy.attributes.orEmpty().none { it.key.orEmpty().startsWith(StateAttributes.VALUE_PREFIX) })
            assertTrue(copy.attributes.orEmpty().none { it.key.orEmpty().startsWith(StateAttributes.END_VALUE_PREFIX) })
        }
    }

    @Test
    fun `with an empty snapshot at start verbose shows end values only`() {
        val spanService = pipeline(rendering = "verbose")
        val span = spanService.startSpan("span")
        change(network, "wifi")
        span.stop()

        assertEquals(
            mapOf<String, Any>(
                StateAttributes.END_SEQUENCE to 1L,
                StateAttributes.END_VALUE_PREFIX + "network" to "wifi",
            ),
            appExporter.exportedSpans.single().attributes.filterKeys { it.startsWith(StateAttributes.STEM) },
        )
    }

    @Test
    fun `the onStart span reference exposes end values after the span finishes`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        val span = spanService.startSpan("span")
        val heldFromStart = appProcessor.handedAtStart.single()
        assertEquals("wifi", heldFromStart.attributes[StateAttributes.VALUE_PREFIX + "network"])
        assertFalse(heldFromStart.attributes.containsKey(StateAttributes.END_VALUE_PREFIX + "network"))

        change(network, "none")
        span.stop()

        assertEquals("wifi", heldFromStart.attributes[StateAttributes.VALUE_PREFIX + "network"])
        assertEquals("none", heldFromStart.attributes[StateAttributes.END_VALUE_PREFIX + "network"])
        assertEquals("none", heldFromStart.toSpanData().attributes[StateAttributes.END_VALUE_PREFIX + "network"])
        // and so do the span as it was ending and the span that has ended
        assertEquals("none", appProcessor.attributesAtEnding.single()[StateAttributes.END_VALUE_PREFIX + "network"])
        assertEquals("none", appProcessor.attributesAtEnd.single()[StateAttributes.END_VALUE_PREFIX + "network"])
    }

    @Test
    fun `a span that is discarded still shows its start values to whatever was handed it`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        val span = spanService.startSpan("span")
        val heldFromStart = appProcessor.handedAtStart.single()

        span.discard()
        change(network, "none")

        assertEquals("wifi", heldFromStart.attributes[StateAttributes.VALUE_PREFIX + "network"])
        assertTrue(appExporter.exportedSpans.isEmpty())
    }

    @Test
    fun `a span started from inside a processor's callback keeps its own values apart from the outer span's`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        var inner: EmbraceSpan? = null
        appProcessor.onStartAction = { span ->
            if (span.name == "emb-outer") {
                change(network, "none")
                inner = spanService.startSpan("inner")
            }
        }
        spanService.startSpan("outer")

        val shownAtStart = appProcessor.handedAtStart.associate {
            it.name to it.attributes[StateAttributes.VALUE_PREFIX + "network"]
        }
        assertEquals(mapOf<String, Any?>("emb-outer" to "wifi", "emb-inner" to "none"), shownAtStart)
        assertTrue(checkNotNull(inner).isRecording)
    }

    @Test
    fun `an unlinked span started and ended inside a processor's callback shows none of the outer span's values`() {
        val spanService = pipeline(rendering = "verbose")
        val longAgo = clock.now()
        clock.tick(10)
        repeat(70) { index ->
            change(network, "value-$index")
            clock.tick(1)
        }
        appProcessor.onStartAction = { span ->
            if (span.name == "emb-outer") {
                spanService.startSpan("inner", startTimeMs = longAgo).stop()
            }
        }
        spanService.startSpan("outer").stop()

        val innerAtStart = appProcessor.handedAtStart.single { it.name == "emb-inner" }
        assertTrue(innerAtStart.attributes.keys.none { it.startsWith(StateAttributes.STEM) })
        val innerExported = appExporter.exportedSpans.single { it.name == "emb-inner" }
        assertTrue(innerExported.attributes.keys.none { it.startsWith(StateAttributes.STEM) })
        val outerExported = appExporter.exportedSpans.single { it.name == "emb-outer" }
        assertEquals("value-69", outerExported.attributes[StateAttributes.VALUE_PREFIX + "network"])
    }

    @Test
    fun `a private span is not shown to an app's processor`() {
        val spanService = pipeline(rendering = "verbose")
        change(network, "wifi")
        spanService.startSpan("span", private = true).stop()

        assertTrue(appProcessor.handedAtStart.isEmpty())
        assertNull(appExporter.exportedSpans.firstOrNull())
    }

    private fun change(declaration: StateDeclaration, text: String, generated: Boolean = false) {
        recorder.onDeclaration(declaration)
        recorder.onUpdate(
            StateUpdate(
                declaration = declaration,
                value = StateValue.of(text, generated),
                timestampMs = clock.now(),
                attributes = emptyMap(),
                reportedDrops = 0,
            ),
        )
    }

    private fun pipeline(journaled: Boolean = true, rendering: String = ""): SpanService {
        val config = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = LogSinkImpl(FakeErrorHandler()),
            sdkName = "test-sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.test.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            processIdentifierProvider = { "process" },
            externalExportDispatcher = immediateExportDispatcher(),
            externalConfig = ExternalOtelConfig().apply {
                addSpanExporter(appExporter)
                addSpanProcessor(appProcessor)
            },
            clock = clock,
            stateSnapshotsProvider = { if (journaled) recorder else null },
            configuredStateRendering = rendering,
        )
        val otelClock = FakeOtelKotlinClock(clock)
        val wrapper = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = config,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = FakeErrorHandler(),
            useKotlinSdk = true,
        )
        val dataValidator = DataValidator(telemetryService = telemetry)
        return SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _: EmbraceSpan?, _: Boolean, _: EmbType -> true },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = dataValidator,
                telemetryService = telemetry,
                errorHandler = FakeErrorHandler(),
                stateLinkerProvider = { config.spanStateLinker },
            ),
            tracer = wrapper.sdkTracer,
            openTelemetry = wrapper.openTelemetryKotlin,
        )
    }

    private fun Span.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

    /**
     * Keeps every span it is handed, and what each showed at that moment.
     */
    private class RecordingSpanProcessor : SpanProcessor {
        var onStartAction: (ReadWriteSpan) -> Unit = {}
        var onEndingAction: (ReadWriteSpan) -> Unit = {}
        val handedAtStart = mutableListOf<ReadWriteSpan>()
        val handedAtEnd = mutableListOf<ReadableSpan>()
        val attributesAtStart = mutableListOf<Map<String, Any>>()
        val attributesAtEnding = mutableListOf<Map<String, Any>>()
        val attributesAtEnd = mutableListOf<Map<String, Any>>()

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            handedAtStart.add(span)
            attributesAtStart.add(span.attributes.toMap())
            onStartAction(span)
        }

        override fun onEnding(span: ReadWriteSpan) {
            attributesAtEnding.add(span.attributes.toMap())
            onEndingAction(span)
        }

        override fun onEnd(span: ReadableSpan) {
            handedAtEnd.add(span)
            attributesAtEnd.add(span.attributes.toMap())
        }

        override fun isStartRequired(): Boolean = true
        override fun isEndRequired(): Boolean = true
        override fun isOnEndingRequired(): Boolean = true
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
    }
}
