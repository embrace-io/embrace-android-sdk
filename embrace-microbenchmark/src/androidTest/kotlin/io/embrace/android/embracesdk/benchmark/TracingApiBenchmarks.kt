package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.spans.EmbraceSpan
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class TracingApiBenchmarks(private val otelSdkMode: OtelSdkMode) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private val attributesPairs = (1..ATTRIBUTES_PER_SPAN).map { Pair("test-key-$it", "test-long-ish-values-$it") }
    private val eventNames = (1..EVENTS_PER_SPAN).map { "test-span-event-name-$it" }
    private val extraAttributes = mapOf(attributesPairs.first().first to attributesPairs.first().second)

    private lateinit var harness: TelemetryDestinationHarness
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanService: SpanService

    @Before
    fun setup() {
        harness = TelemetryDestinationHarness(otelSdkMode.useKotlinSdk)
        spanRepository = harness.spanRepository
        spanService = harness.spanService
    }

    @Test
    fun createSpans() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    createSpan(
                        name = "test",
                    )
                }
            }
            cleanup()
        }
    }

    @Test
    fun createSpansWithEverything() {
        benchmarkRule.measureRepeated {
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    createSpan(
                        name = "test",
                        attributes = true,
                        events = true,
                        links = true,
                    )
                }
            }
            cleanup()
        }
    }

    @Test
    fun startSpans() {
        benchmarkRule.measureRepeated {
            val spans = mutableListOf<EmbraceSpan>()
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    spans.add(createSpan("test"))
                }
            }

            spans.forEach {
                it.start()
            }

            stopAndCleanup(spans)
        }
    }

    @Test
    fun startSpansWithEverything() {
        benchmarkRule.measureRepeated {
            val spans = mutableListOf<EmbraceSpan>()
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    spans.add(
                        createSpan(
                            name = "test",
                            attributes = true,
                            events = true,
                            links = true,
                        )
                    )
                }
            }

            spans.forEach {
                it.start()
            }

            stopAndCleanup(spans)
        }
    }

    @Test
    fun stopSpans() {
        benchmarkRule.measureRepeated {
            val spans = mutableListOf<EmbraceSpan>()
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    spans.add(createSpan(name = "test", start = true))
                }
            }

            spans.forEach {
                it.end()
            }

            verifyAndCleanup()
        }
    }

    @Test
    fun stopSpansWithEverything() {
        benchmarkRule.measureRepeated {
            val spans = mutableListOf<EmbraceSpan>()
            runWithMeasurementDisabled {
                repeat(TOTAL_SPAN_COUNT) {
                    spans.add(
                        createSpan(
                            name = "test",
                            attributes = true,
                            events = true,
                            links = true,
                            start = true,
                        )
                    )
                }
            }

            spans.forEach {
                it.end()
            }

            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopSpans() {
        benchmarkRule.measureRepeated {
            val spans = mutableListOf<EmbraceSpan>()
            repeat(TOTAL_SPAN_COUNT) {
                spans.add(createSpan(name = "test", start = true))
            }
            spans.forEach {
                it.end()
            }
            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopTrace() {
        benchmarkRule.measureRepeated {
            createAndStartTrace().stopTrace()
            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopTraceWithAttributes() {
        benchmarkRule.measureRepeated {
            createAndStartTrace(attributes = true).stopTrace()
            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopTraceWithEvents() {
        benchmarkRule.measureRepeated {
            createAndStartTrace(events = true).stopTrace()
            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopTraceWithLinks() {
        benchmarkRule.measureRepeated {
            createAndStartTrace(links = true).stopTrace()
            verifyAndCleanup()
        }
    }

    @Test
    fun startAndStopTraceWithEverything() {
        benchmarkRule.measureRepeated {
            createAndStartTrace(
                attributes = true,
                events = true,
                links = true
            ).stopTrace()
            verifyAndCleanup()
        }
    }

    /**
     * Return a list of spans that belong to the same trace
     */
    private fun createAndStartTrace(
        attributes: Boolean = false,
        events: Boolean = false,
        links: Boolean = false,
    ): List<EmbraceSpan> {
        val traceSpans = mutableListOf<EmbraceSpan>()
        val parent = createSpan(
            name = "parent",
            attributes = attributes,
            events = events,
            start = true
        ).apply {
            traceSpans.add(this)
        }
        repeat(TOTAL_SPAN_COUNT - 1) {
            traceSpans.add(
                createSpan(
                    name = "child",
                    parent = parent,
                    attributes = attributes,
                    events = events,
                    links = links,
                    start = true
                )
            )
        }
        return traceSpans
    }

    private fun List<EmbraceSpan>.stopTrace() {
        forEach {
            if (it.parent != null) {
                it.end()
            }
        }
        single { it.parent == null }.end()
    }

    private fun createSpan(
        name: String,
        parent: EmbraceSpan? = null,
        attributes: Boolean = false,
        events: Boolean = false,
        links: Boolean = false,
        start: Boolean = false,
    ): EmbraceSpan {
        return checkNotNull(spanService.createSpan(name = name, parent = parent) as EmbraceSpan).apply {
            if (start) {
                start()
            }
            if (attributes) {
                attributesPairs.forEach {
                    setAttribute(it.first, it.second)
                }
            }

            if (events) {
                eventNames.forEach {
                    addEvent(name = it, timestampMs = null, attributes = extraAttributes)
                }
            }

            if (links && parent != null) {
                repeat(LINKS_PER_SPAN) {
                    addLink(linkedSpanContext = parent, attributes = extraAttributes)
                }
            }
        }
    }

    private fun BenchmarkRule.Scope.stopAndCleanup(spans: List<EmbraceSpan>) {
        runWithMeasurementDisabled {
            spans.forEach {
                it.end()
            }
        }
        verifyAndCleanup()
    }

    private fun BenchmarkRule.Scope.verifyAndCleanup() {
        runWithMeasurementDisabled {
            assertEquals(TOTAL_SPAN_COUNT, spanRepository.completedOtelSpans().size)
            cleanup()
        }
    }

    private fun cleanup(): List<Span> {
        spanRepository.flushOtelSpans()
        return harness.currentSessionPartSpan.endSession(true)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val TOTAL_SPAN_COUNT = 10
        private const val ATTRIBUTES_PER_SPAN = 20
        private const val EVENTS_PER_SPAN = 10
        private const val LINKS_PER_SPAN = 5
    }
}
