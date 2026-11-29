package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.StateWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Real spans made through the span service with the whole OpenTelemetry stack behind them, as the SDK builds it.
 */
internal class StateSpanStack(
    otelSdkMode: OtelSdkMode,
    stateAssociation: StateAssociation?,
    externalConfig: ExternalOtelConfig = ExternalOtelConfig(),
) {
    val clock = FakeClock()
    val spanRepository = SpanRepository(FakeErrorHandler())
    val spanService: SpanServiceImpl

    init {
        val otelClock = FakeOtelKotlinClock(clock)
        val dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
        val otelSdkWrapper = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = OtelSdkConfig(
                spanRepository = spanRepository,
                logSink = LogSinkImpl(FakeErrorHandler()),
                sdkName = "test-sdk",
                sdkVersion = "1.0",
                appVersion = "1.0.0",
                packageName = "com.test.app",
                systemInfo = SystemInfo(),
                uuidSource = TestUuidSource(),
                processIdentifierProvider = { "fake-pid" },
                externalExportDispatcher = immediateExportDispatcher(),
                externalConfig = externalConfig,
                stateAssociation = stateAssociation,
            ),
            spanServiceProvider = ::FakeSpanService,
            errorHandler = FakeErrorHandler(),
            useKotlinSdk = otelSdkMode.useKotlinSdk,
        )
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _, _, _ -> true },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = dataValidator,
                telemetryService = FakeInternalTelemetryService(),
                errorHandler = FakeErrorHandler(),
                stateAssociation = stateAssociation,
            ),
            tracer = otelSdkWrapper.sdkTracer,
            openTelemetry = otelSdkWrapper.openTelemetryKotlin,
        )
    }

    fun start(startTimeMs: Long): EmbraceSdkSpan = spanService.createSpan("test-span").also {
        assertTrue(it.start(startTimeMs))
    }

    fun lastPayload(): Span = spanRepository.completedOtelSpans().last()
}

internal fun StateWindow.change(name: String, value: String, timeMs: Long, generated: Boolean = false) {
    val seq = current().seq + 1
    add(current().with(seq, name, StateValue(value, generated)), timeMs)
}

@RunWith(Parameterized::class)
internal class SpanStateLinkTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var window: StateWindow
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var stack: StateSpanStack
    private var base = 0L

    @Before
    fun setUp() {
        window = StateWindow()
        spanExporter = FakeSpanExporter()
        stack = stack(StateAssociation(window, appReceivesLogs = false, appReceivesSpans = true, verbose = false))
        base = stack.clock.now()
    }

    @Test
    fun `a span started with no state values gets only an end sequence number if a state changes during its run`() {
        val span = stack.start(base)
        window.change("a", "x", base + 50)
        span.stop(endTimeMs = base + 100)

        assertNull(exportedSeq())
        assertEquals(1L, exportedEndSeq())
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertEquals("1", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `a span that starts after a change carries that change's number and no end number if nothing changes`() {
        window.change("a", "x", base - 200)
        window.change("a", "y", base - 100)
        window.change("b", "z", base - 50)

        stack.start(base).stop(endTimeMs = base + 100)

        assertEquals(3L, exportedSeq())
        assertNull(exportedEndSeq())
        assertEquals("3", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `a span gets the sequence number of the latest change when a state changes during its run`() {
        window.change("a", "x", base - 100)
        val span = stack.start(base)
        window.change("a", "y", base + 20)
        window.change("b", "z", base + 40)
        span.stop(endTimeMs = base + 100)

        assertEquals(1L, exportedSeq())
        assertEquals(3L, exportedEndSeq())
        assertEquals("1", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertEquals("3", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `a span recorded after it has finished gets its sequence numbers from its own start and end times`() {
        window.change("a", "x", base + 100)
        window.change("a", "y", base + 200)
        window.change("a", "z", base + 300)

        assertTrue(stack.spanService.recordCompletedSpan(name = "test-span", startTimeMs = base + 150, endTimeMs = base + 250))

        assertEquals(1L, exportedSeq())
        assertEquals(2L, exportedEndSeq())
        assertEquals("1", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertEquals("2", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `a span that starts before every snapshot kept carries neither number, also when it ends`() {
        repeat(SNAPSHOTS_BEYOND_WINDOW) { n -> window.change("a", "v$n", base + 1 + n) }

        stack.start(base + 3).stop(endTimeMs = base + 1_000)

        assertNull(exportedSeq())
        assertNull(exportedEndSeq())
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `a span whose end time predates the oldest snapshot keeps its start sequence number and gets no end number`() {
        repeat(5) { n -> window.change("a", "v$n", base + 1 + n) }
        val span = stack.start(base + 5)
        repeat(SNAPSHOTS_BEYOND_WINDOW) { n -> window.change("a", "w$n", base + 6 + n) }

        span.stop(endTimeMs = base + 10)

        assertEquals(5L, exportedSeq())
        assertNull(exportedEndSeq())
        assertEquals("5", stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    @Test
    fun `the snapshot of a running span carries the start number as text`() {
        window.change("a", "x", base - 100)
        val span = stack.start(base)

        assertEquals("1", checkNotNull(span.snapshot()).attributes?.findAttributeValue(StateAttributes.SEQ))
    }

    @Test
    fun `spans carry neither number without a state association`() {
        stack = stack(null)
        window.change("a", "x", base - 100)

        val span = stack.start(base)
        window.change("a", "y", base + 50)
        assertFalse(checkNotNull(span.snapshot()).attributes.orEmpty().any { it.key == StateAttributes.SEQ })
        span.stop(endTimeMs = base + 100)

        assertNull(exportedSeq())
        assertNull(exportedEndSeq())
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.SEQ))
        assertNull(stack.lastPayload().attributes?.findAttributeValue(StateAttributes.END_SEQ))
    }

    private fun stack(association: StateAssociation?) = StateSpanStack(
        otelSdkMode = otelSdkMode,
        stateAssociation = association,
        externalConfig = ExternalOtelConfig().apply { addSpanExporter(spanExporter) },
    )

    private fun exportedSeq(): Any? = spanExporter.exportedSpans.last().attributes[StateAttributes.SEQ]

    private fun exportedEndSeq(): Any? = spanExporter.exportedSpans.last().attributes[StateAttributes.END_SEQ]

    companion object {
        private const val SNAPSHOTS_BEYOND_WINDOW = 70

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
