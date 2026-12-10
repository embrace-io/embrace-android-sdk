package io.embrace.android.embracesdk.otel.java

import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.opentelemetry.kotlin.aliases.OtelJavaSpanContext
import io.opentelemetry.kotlin.aliases.OtelJavaTraceFlags
import io.opentelemetry.kotlin.aliases.OtelJavaTraceState
import io.opentelemetry.kotlin.tracing.toOtelJavaSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SpanContextExtTest {

    @Test
    fun `remote span context adapts and converts back`() {
        val traceState = OtelJavaTraceState.builder().put("vendor", "value").build()
        val otel = OtelJavaSpanContext.createFromRemoteParent(TRACE_ID, SPAN_ID, OtelJavaTraceFlags.getSampled(), traceState)
        val ctx = otel.toEmbraceSpanContext()

        assertTrue(ctx.isValid)
        assertTrue(ctx.isRemote)
        assertTrue(ctx.traceFlags.isSampled)
        assertEquals(TRACE_ID, ctx.traceId)
        assertEquals(SPAN_ID, ctx.spanId)
        assertEquals(mapOf("vendor" to "value"), ctx.traceState.asMap())
        assertEquals(otel, ctx.toOtelSpanContext().toOtelJavaSpanContext())
    }

    @Test
    fun `invalid span context adapts to an invalid context`() {
        assertFalse(OtelJavaSpanContext.getInvalid().toEmbraceSpanContext().isValid)
    }

    private companion object {
        const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        const val SPAN_ID = "00f067aa0ba902b7"
    }
}
