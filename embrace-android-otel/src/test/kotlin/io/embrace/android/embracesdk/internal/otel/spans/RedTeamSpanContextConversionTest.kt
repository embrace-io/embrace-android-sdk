package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.context.TraceFlags
import io.embrace.android.embracesdk.context.TraceState
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team tests for SpanContext conversions (C7, cases 2.4, 2.6, 2.7, 2.16 and 2.17).
 * Belongs at embrace-android-otel/src/test/kotlin/io/embrace/android/embracesdk/internal/otel/spans/.
 */
internal class RedTeamSpanContextConversionTest {

    // 2.4: a W3C trace state is ordered, so a copy must keep the order of its entries
    @Test
    fun `C7 2_4 copying keeps every trace state entry in order`() {
        val entries = (1..10).map { "vendor$it" to "value$it" }
        val source = createSpanContext(TRACE_ID, SPAN_ID) {
            isSampled = true
            traceState { entries.forEach { (key, value) -> put(key, value) } }
        }
        val copy = source.copyToEmbraceSpanContext()
        assertEquals(entries, copy.traceState.asMap().toList())
        assertEquals(entries, copy.toOtelSpanContext().traceState.asMap().toList())
        assertEquals(source.toEmbraceSpanContext(), copy)
    }

    @Test
    fun `C7 2_4 copying an empty trace state gives an empty trace state`() {
        val copy = createSpanContext(TRACE_ID, SPAN_ID).copyToEmbraceSpanContext()
        assertTrue(copy.traceState.asMap().isEmpty())
        assertFalse(copy.traceFlags.isSampled)
        assertFalse(copy.isRemote)
    }

    // 2.6: a caller-implemented context whose trace state holds an entry W3C does not allow still converts, without that entry
    @Test
    fun `C7 2_6 caller context with an invalid trace state entry converts without it`() {
        val converted = CallerSpanContext(state = linkedMapOf("ok" to "1", "BAD KEY" to "2")).toOtelSpanContext()
        assertEquals(TRACE_ID, converted.traceId)
        assertEquals(mapOf("ok" to "1"), converted.traceState.asMap())
    }

    // 2.7: the caller keeps the byte arrays it handed over
    @Test
    fun `C7 2_7 converted context does not change when the caller mutates its byte arrays`() {
        val caller = CallerSpanContext()
        val converted = caller.toOtelSpanContext()
        caller.traceIdBytes.fill(0)
        caller.spanIdBytes.fill(0)
        assertEquals(TRACE_ID, converted.traceId)
        assertEquals(SPAN_ID, converted.spanId)
        assertTrue(converted.isValid)
    }

    // 2.16: the invalid context is one shared value with all-zero IDs
    @Test
    fun `C7 2_16 no-op span context is the shared invalid context`() {
        assertSame(invalidEmbraceSpanContext, NoopEmbraceSdkSpan.spanContext)
        assertFalse(NoopEmbraceSdkSpan.isValid)
        assertEquals("0".repeat(32), NoopEmbraceSdkSpan.traceId)
        assertEquals("0".repeat(16), NoopEmbraceSdkSpan.spanId)
    }

    // 2.17: SpanContext KDoc: equality is not defined across implementations; IDs are what to compare
    @Test
    fun `C7 2_17 equality across implementations`() {
        val otel = createSpanContext(TRACE_ID, SPAN_ID) { isSampled = true }
        val backed = otel.toEmbraceSpanContext()
        val caller = CallerSpanContext()
        assertEquals(backed, otel.toEmbraceSpanContext())
        assertEquals(backed.hashCode(), otel.toEmbraceSpanContext().hashCode())
        assertNotEquals(backed, caller)
        assertEquals(backed.traceId to backed.spanId, caller.traceId to caller.spanId)
    }

    private class CallerSpanContext(state: Map<String, String> = emptyMap()) : SpanContext {
        override val traceId: String = TRACE_ID
        override val traceIdBytes: ByteArray = createSpanContext(TRACE_ID, SPAN_ID).traceIdBytes.copyOf()
        override val spanId: String = SPAN_ID
        override val spanIdBytes: ByteArray = createSpanContext(TRACE_ID, SPAN_ID).spanIdBytes.copyOf()
        override val traceFlags: TraceFlags = object : TraceFlags {
            override val isSampled: Boolean = true
            override val isRandom: Boolean = false
        }
        override val isValid: Boolean = true
        override val isRemote: Boolean = true
        override val traceState: TraceState = object : TraceState {
            override fun get(key: String): String? = state[key]
            override fun asMap(): Map<String, String> = state
        }
    }

    private companion object {
        const val TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val SPAN_ID = "b7ad6b7169203331"
    }
}
