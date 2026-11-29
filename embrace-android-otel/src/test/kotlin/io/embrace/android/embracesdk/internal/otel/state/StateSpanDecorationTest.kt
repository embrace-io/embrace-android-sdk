package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.state.StateNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs on opentelemetry-kotlin's regular (pure Kotlin) implementation.
 */
internal class StateSpanDecorationTest {

    private lateinit var state: StateFixture

    @Before
    fun setup() {
        state = StateFixture()
        state.set("screen", "Home")
        state.set("theme", "dark")
        state.set("mode", "auto", system = true)
        state.clock.tick(10)
    }

    @Test
    fun `external exporters get start values and the end values that changed`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE)
        val span = pipeline.sdk.sdkTracer.startSpan("work")
        state.clock.tick(10)
        state.set("screen", "Settings")
        state.set("mode", "manual", system = true)
        state.clock.tick(10)
        span.end()

        val handed = pipeline.spanExporter.exportedSpans.single().attributes
        assertEquals("Home", handed["${StateNames.VALUE_PREFIX}screen"])
        assertEquals("dark", handed["${StateNames.VALUE_PREFIX}theme"])
        assertEquals("auto", handed["${StateNames.VALUE_PREFIX}mode"])
        assertEquals("system", handed["${StateNames.VALUE_TYPE_PREFIX}mode"])
        assertEquals("Settings", handed["${StateNames.END_VALUE_PREFIX}screen"])
        assertEquals("manual", handed["${StateNames.END_VALUE_PREFIX}mode"])
        assertEquals("system", handed["${StateNames.END_VALUE_TYPE_PREFIX}mode"])
        assertFalse(handed.containsKey("${StateNames.END_VALUE_PREFIX}theme"))
    }

    @Test
    fun `external span processors get the values on start and on end`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE)
        val span = pipeline.sdk.sdkTracer.startSpan("work")
        state.clock.tick(10)
        state.set("screen", "Settings")
        state.clock.tick(10)
        span.end()

        assertEquals("Home", pipeline.startedSpanAttributes.single()["${StateNames.VALUE_PREFIX}screen"])
        assertFalse(pipeline.startedSpanAttributes.single().containsKey("${StateNames.END_VALUE_PREFIX}screen"))
        val ended = pipeline.endedSpanAttributes.single()
        assertEquals("Home", ended["${StateNames.VALUE_PREFIX}screen"])
        assertEquals("Settings", ended["${StateNames.END_VALUE_PREFIX}screen"])
    }

    @Test
    fun `a span with no change has no end values`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE)
        val span = pipeline.sdk.sdkTracer.startSpan("work")
        state.clock.tick(10)
        span.end()

        val handed = pipeline.spanExporter.exportedSpans.single().attributes
        assertEquals("Home", handed["${StateNames.VALUE_PREFIX}screen"])
        assertTrue(handed.keys.none { it.startsWith(StateNames.END_VALUE_PREFIX) })
    }

    @Test
    fun `the stored span never has the values`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE)
        val span = pipeline.sdk.sdkTracer.startSpan("work")
        state.clock.tick(10)
        state.set("screen", "Settings")
        state.clock.tick(10)
        span.end()

        val stored = pipeline.spanRepository.completedOtelSpans().single()
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.VALUE_PREFIX) == true })
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.END_VALUE_PREFIX) == true })
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.VALUE_TYPE_PREFIX) == true })
        assertEquals("Home", pipeline.spanExporter.exportedSpans.single().attributes["${StateNames.VALUE_PREFIX}screen"])
    }

    @Test
    fun `a span without a state link gets no values`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE)
        val oldStart = (state.clock.now() - 100_000).millisToNanos()
        state.clock.tick(10)
        repeat(70) {
            state.set("screen", "value-$it")
            state.clock.tick(1)
        }
        val span = pipeline.sdk.sdkTracer.startSpan("work", startTimestamp = oldStart)
        span.end()

        val handed = pipeline.spanExporter.exportedSpans.single().attributes
        assertTrue(handed.keys.none { it.startsWith(StateNames.STEM) })
        assertTrue(pipeline.startedSpanAttributes.single().keys.none { it.startsWith(StateNames.STEM) })
    }

    @Test
    fun `the association rendering gives span receivers no values`() {
        val pipeline = StatePipeline(state, StateRendering.ASSOCIATION)
        val span = pipeline.sdk.sdkTracer.startSpan("work")
        state.clock.tick(10)
        state.set("screen", "Settings")
        span.end()

        assertTrue(pipeline.spanExporter.exportedSpans.single().attributes.keys.none { it.startsWith(StateNames.STEM) })
        assertTrue(pipeline.startedSpanAttributes.single().keys.none { it.startsWith(StateNames.STEM) })
    }

    @Test
    fun `the process identifier is in the resource only with app state capture on`() {
        val recorded = StatePipeline(state, StateRendering.VERBOSE, processIdentifier = "launch-1")
        val withState = FakeAttributesMutator().apply(recorded.config.resourceAction).attributes
        assertEquals("launch-1", withState["emb.process_identifier"])

        val unrecorded = OtelSdkConfig(
            spanRepository = recorded.spanRepository,
            logSink = recorded.logSink,
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "2.5.1",
            packageName = "com.test.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            processIdentifierProvider = { "launch-1" },
            externalExportDispatcher = immediateExportDispatcher(),
        )
        val without = FakeAttributesMutator().apply(unrecorded.resourceAction).attributes
        assertNull(without["emb.process_identifier"])
    }

    @Test
    fun `the resource that reaches an external exporter carries the process identifier`() {
        val pipeline = StatePipeline(state, StateRendering.VERBOSE, processIdentifier = "launch-2")
        pipeline.sdk.sdkTracer.startSpan("work").end()

        assertEquals("launch-2", pipeline.spanExporter.exportedSpans.single().resource.attributes["emb.process_identifier"])
    }
}
