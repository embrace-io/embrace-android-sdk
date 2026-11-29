package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateWindow
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Remembers the attributes of each span it is handed, and writes one of its own as the span starts.
 */
private class RecordingSpanProcessor : SpanProcessor {
    val atStart = mutableListOf<Map<String, Any>>()
    val atEnding = mutableListOf<Map<String, Any>>()
    val atEnd = mutableListOf<Map<String, Any>>()

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        atStart.add(span.attributes.toMap())
        span.setStringAttribute(APP_ATTRIBUTE, "set-by-app")
    }

    override fun onEnding(span: ReadWriteSpan) {
        atEnding.add(span.attributes.toMap())
    }

    override fun onEnd(span: ReadableSpan) {
        atEnd.add(span.attributes.toMap())
    }

    override fun isStartRequired(): Boolean = true
    override fun isEndRequired(): Boolean = true
    override fun isOnEndingRequired(): Boolean = true
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    companion object {
        const val APP_ATTRIBUTE = "app.attr"
    }
}

@RunWith(Parameterized::class)
internal class SpanStateValuesTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var window: StateWindow
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var appProcessor: RecordingSpanProcessor
    private lateinit var association: StateAssociation
    private lateinit var stack: StateSpanStack
    private var base = 0L

    @Before
    fun setUp() {
        window = StateWindow()
        spanExporter = FakeSpanExporter()
        appProcessor = RecordingSpanProcessor()
        build(verbose = true, appReceivesSpans = true)
        base = stack.clock.now()
    }

    @Test
    fun `the app's exporter sees state values from span start and end, while the stored payload sees none`() {
        addInitialStates()
        val span = stack.start(base)
        assertEquals(1, spanValues().size())
        window.change("network", "cell", base + 20)
        window.change("screen", "Backgrounded", base + 30, generated = true)

        span.stop(endTimeMs = base + 50)

        val exported = spanExporter.exportedSpans.single().attributes
        assertEquals("wifi", exported[StateAttributes.VALUE_PREFIX + "network"])
        assertEquals("Initializing", exported[StateAttributes.VALUE_PREFIX + "screen"])
        assertEquals(StateAttributes.VALUE_TYPE_SYSTEM, exported[StateAttributes.VALUE_TYPE_PREFIX + "screen"])
        assertEquals("normal", exported[StateAttributes.VALUE_PREFIX + "power"])
        assertEquals("cell", exported[StateAttributes.END_VALUE_PREFIX + "network"])
        assertEquals("Backgrounded", exported[StateAttributes.END_VALUE_PREFIX + "screen"])
        assertEquals(StateAttributes.VALUE_TYPE_SYSTEM, exported[StateAttributes.END_VALUE_TYPE_PREFIX + "screen"])
        assertFalse(exported.containsKey(StateAttributes.END_VALUE_PREFIX + "power"))
        assertFalse(exported.containsKey(StateAttributes.VALUE_TYPE_PREFIX + "network"))

        val stored = stack.lastPayload().attributes.orEmpty().mapNotNull { it.key }
        assertEquals(emptyList<String>(), stored.filter { it.startsWith("emb.app.state.") && it !in NUMBERS })
        assertTrue(stored.containsAll(NUMBERS))
    }

    @Test
    fun `the app's span processor sees the state values at span start, at ending and after ending, and its writes reach the span`() {
        addInitialStates()
        val span = stack.start(base)
        window.change("network", "cell", base + 20)

        span.stop(endTimeMs = base + 50)

        val atStart = appProcessor.atStart.single()
        assertEquals("wifi", atStart[StateAttributes.VALUE_PREFIX + "network"])
        assertEquals(StateAttributes.VALUE_TYPE_SYSTEM, atStart[StateAttributes.VALUE_TYPE_PREFIX + "screen"])
        assertFalse(atStart.containsKey(StateAttributes.END_VALUE_PREFIX + "network"))

        listOf(appProcessor.atEnding.single(), appProcessor.atEnd.single()).forEach { seen ->
            assertEquals("wifi", seen[StateAttributes.VALUE_PREFIX + "network"])
            assertEquals("cell", seen[StateAttributes.END_VALUE_PREFIX + "network"])
        }
        assertEquals("set-by-app", spanExporter.exportedSpans.single().attributes[RecordingSpanProcessor.APP_ATTRIBUTE])
    }

    @Test
    fun `nothing is kept for a span once it has ended, or once it is discarded`() {
        addInitialStates()

        val ended = stack.start(base)
        val discarded = stack.start(base)
        assertEquals(2, spanValues().size())

        ended.stop(endTimeMs = base + 10)
        assertEquals(1, spanValues().size())

        assertTrue(discarded.discard())
        assertEquals(0, spanValues().size())
    }

    @Test
    fun `a span that is not linked to the window shows no values`() {
        repeat(SNAPSHOTS_BEYOND_WINDOW) { n -> window.change("network", "v$n", base + 1 + n) }

        stack.start(base + 3).also { assertEquals(0, spanValues().size()) }.stop(endTimeMs = base + 1_000)

        val exported = spanExporter.exportedSpans.single().attributes
        assertEquals(emptyList<String>(), exported.keys.filter { it.startsWith("emb.app.state.") })
    }

    @Test
    fun `no values are kept or shown unless the association is verbose and the app receives spans`() {
        listOf(false to true, true to false, false to false).forEach { (verbose, appReceivesSpans) ->
            spanExporter.exportedSpans.clear()
            build(verbose = verbose, appReceivesSpans = appReceivesSpans)
            base = stack.clock.now()
            addInitialStates()

            stack.start(base).stop(endTimeMs = base + 10)

            assertNull(association.spanValues)
            val exported = spanExporter.exportedSpans.single().attributes
            assertNotNull(exported[StateAttributes.SEQ])
            assertEquals(
                emptyList<String>(),
                exported.keys.filter { it.startsWith("emb.app.state.") && it != StateAttributes.SEQ },
            )
        }
    }

    private fun build(verbose: Boolean, appReceivesSpans: Boolean) {
        window = StateWindow()
        association = StateAssociation(window, appReceivesLogs = false, appReceivesSpans = appReceivesSpans, verbose = verbose)
        stack = StateSpanStack(
            otelSdkMode = otelSdkMode,
            stateAssociation = association,
            externalConfig = ExternalOtelConfig().apply {
                addSpanExporter(spanExporter)
                addSpanProcessor(appProcessor)
            },
        )
    }

    private fun addInitialStates() {
        window.change("network", "wifi", base - 100)
        window.change("screen", "Initializing", base - 90, generated = true)
        window.change("power", "normal", base - 80)
    }

    private fun spanValues(): SpanStateValues = checkNotNull(association.spanValues)

    companion object {
        private const val SNAPSHOTS_BEYOND_WINDOW = 70
        private val NUMBERS = listOf(StateAttributes.SEQ, StateAttributes.END_SEQ)

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
