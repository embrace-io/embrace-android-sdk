package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.context.TraceFlags
import io.embrace.android.embracesdk.context.TraceState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import io.opentelemetry.kotlin.tracing.SpanContext as OtelSpanContext

internal class OtelBackedSpanContextTest {

    private val otel = OtelSpanContext.create(TRACE_ID, SPAN_ID) {
        isSampled = true
        isRandom = true
        isRemote = true
        traceState { put("vendor", "value") }
    }

    @Test
    fun `exposes every OTel span context property and unwraps to the same instance`() {
        val ctx = otel.toEmbraceSpanContext()
        assertEquals(TRACE_ID, ctx.traceId)
        assertEquals(SPAN_ID, ctx.spanId)
        assertArrayEquals(otel.traceIdBytes, ctx.traceIdBytes)
        assertArrayEquals(otel.spanIdBytes, ctx.spanIdBytes)
        assertTrue(ctx.traceFlags.isSampled)
        assertTrue(ctx.traceFlags.isRandom)
        assertTrue(ctx.isValid)
        assertTrue(ctx.isRemote)
        assertEquals("value", ctx.traceState.get("vendor"))
        assertNull(ctx.traceState.get("missing"))
        assertEquals(mapOf("vendor" to "value"), ctx.traceState.asMap())
        assertEquals(otel.toEmbraceSpanContext(), ctx)
        assertSame(otel, ctx.toOtelSpanContext())
    }

    @Test
    fun `a caller-implemented span context converts to an equivalent OTel span context`() {
        val converted = CustomSpanContext().toOtelSpanContext()
        assertEquals(TRACE_ID, converted.traceId)
        assertEquals(SPAN_ID, converted.spanId)
        assertTrue(converted.traceFlags.isSampled)
        assertFalse(converted.traceFlags.isRandom)
        assertTrue(converted.isRemote)
        assertEquals(mapOf("vendor" to "value"), converted.traceState.asMap())
    }

    @Test
    fun `a caller-implemented span context with an invalid trace state entry converts without it`() {
        val converted = CustomSpanContext(linkedMapOf("ok" to "1", "BAD KEY" to "2")).toOtelSpanContext()
        assertEquals(TRACE_ID, converted.traceId)
        assertEquals(mapOf("ok" to "1"), converted.traceState.asMap())
    }

    @Test
    fun `a malformed caller-implemented span context converts to an invalid OTel span context`() {
        val malformed = object : SpanContext {
            override val traceId: String = "short"
            override val traceIdBytes: ByteArray = byteArrayOf(1, 2)
            override val spanId: String = "short"
            override val spanIdBytes: ByteArray = byteArrayOf(3)
            override val traceFlags: TraceFlags = invalidEmbraceSpanContext.traceFlags
            override val isValid: Boolean = true
            override val isRemote: Boolean = true
            override val traceState: TraceState = invalidEmbraceSpanContext.traceState
        }
        assertFalse(malformed.toOtelSpanContext().isValid)
    }

    @Test
    fun `a converted span context does not change when the caller mutates its byte arrays`() {
        val caller = CustomSpanContext()
        val converted = caller.toOtelSpanContext()
        caller.traceIdBytes.fill(0)
        caller.spanIdBytes.fill(0)
        assertEquals(TRACE_ID, converted.traceId)
        assertEquals(SPAN_ID, converted.spanId)
        assertTrue(converted.isValid)
    }

    @Test
    fun `copying keeps every trace state entry in order`() {
        val entries = (1..10).map { "vendor$it" to "value$it" }
        val source = OtelSpanContext.create(TRACE_ID, SPAN_ID) {
            isSampled = true
            traceState { entries.forEach { (key, value) -> put(key, value) } }
        }
        val copy = source.copyToEmbraceSpanContext()
        assertEquals(entries, copy.traceState.asMap().toList())
        assertEquals(entries, copy.toOtelSpanContext().traceState.asMap().toList())
        assertEquals(source.toEmbraceSpanContext(), copy)
    }

    @Test
    fun `copying an empty trace state gives an empty trace state`() {
        val copy = OtelSpanContext.create(TRACE_ID, SPAN_ID).copyToEmbraceSpanContext()
        assertTrue(copy.traceState.asMap().isEmpty())
        assertFalse(copy.traceFlags.isSampled)
        assertFalse(copy.isRemote)
    }

    @Test
    fun `no-op span context is the shared invalid context`() {
        assertSame(invalidEmbraceSpanContext, NoopEmbraceSdkSpan.spanContext)
        assertFalse(NoopEmbraceSdkSpan.isValid)
        assertEquals("0".repeat(32), NoopEmbraceSdkSpan.traceId)
        assertEquals("0".repeat(16), NoopEmbraceSdkSpan.spanId)
    }

    @Test
    fun `equality holds between OTel-backed contexts but not across implementations`() {
        val backed = otel.toEmbraceSpanContext()
        val caller = CustomSpanContext()
        assertEquals(backed, otel.toEmbraceSpanContext())
        assertEquals(backed.hashCode(), otel.toEmbraceSpanContext().hashCode())
        assertNotEquals(backed, caller)
        assertEquals(backed.traceId to backed.spanId, caller.traceId to caller.spanId)
    }

    @Test
    fun `only an invalid context with no attributes or trace state is dropped as a link`() {
        val invalidWithTraceState = OtelSpanContext.create("0".repeat(32), "0".repeat(16)) {
            traceState { put("vendor", "value") }
        }.toEmbraceSpanContext()
        assertFalse(invalidWithTraceState.isValid)
        assertTrue(invalidEmbraceSpanContext.isDroppedAsLink(emptyMap()))
        assertFalse(invalidEmbraceSpanContext.isDroppedAsLink(mapOf("key" to "value")))
        assertFalse(invalidWithTraceState.isDroppedAsLink(emptyMap()))
        assertFalse(otel.toEmbraceSpanContext().isDroppedAsLink(emptyMap()))
    }

    private class CustomSpanContext(entries: Map<String, String> = mapOf("vendor" to "value")) : SpanContext {
        override val traceId: String = TRACE_ID
        override val traceIdBytes: ByteArray = OtelSpanContext.create(TRACE_ID, SPAN_ID).traceIdBytes
        override val spanId: String = SPAN_ID
        override val spanIdBytes: ByteArray = OtelSpanContext.create(TRACE_ID, SPAN_ID).spanIdBytes
        override val traceFlags: TraceFlags = object : TraceFlags {
            override val isSampled: Boolean = true
            override val isRandom: Boolean = false
        }
        override val isValid: Boolean = true
        override val isRemote: Boolean = true
        override val traceState: TraceState = object : TraceState {
            override fun get(key: String): String? = entries[key]
            override fun asMap(): Map<String, String> = entries
        }
    }

    private companion object {
        const val TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val SPAN_ID = "b7ad6b7169203331"
    }
}
