package io.embrace.android.embracesdk.otel.kotlin

import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.createInvalidSpanContext
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SpanContextExtTest {

    @Test
    fun `remote span context adapts and converts back`() {
        val otel = createSpanContext(TRACE_ID, SPAN_ID) {
            isSampled = true
            isRemote = true
            traceState { put("vendor", "value") }
        }
        val ctx = otel.toEmbraceSpanContext()

        assertTrue(ctx.isValid)
        assertTrue(ctx.isRemote)
        assertTrue(ctx.traceFlags.isSampled)
        assertEquals(TRACE_ID, ctx.traceId)
        assertEquals(SPAN_ID, ctx.spanId)
        assertEquals(mapOf("vendor" to "value"), ctx.traceState.asMap())
        assertEquals(otel, ctx.toOtelSpanContext())
    }

    @Test
    fun `invalid span context adapts to an invalid context`() {
        assertFalse(createInvalidSpanContext().toEmbraceSpanContext().isValid)
    }

    @Test
    fun `adapted context does not change when a mutable source does`() {
        val base = createSpanContext(TRACE_ID, SPAN_ID)
        val sharedBytes = base.traceIdBytes
        val source = object : SpanContext by base {
            override val traceIdBytes: ByteArray get() = sharedBytes
        }
        val ctx = source.toEmbraceSpanContext()
        sharedBytes.fill(1)

        assertEquals(TRACE_ID, ctx.traceId)
    }

    private companion object {
        const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        const val SPAN_ID = "00f067aa0ba902b7"
    }
}
