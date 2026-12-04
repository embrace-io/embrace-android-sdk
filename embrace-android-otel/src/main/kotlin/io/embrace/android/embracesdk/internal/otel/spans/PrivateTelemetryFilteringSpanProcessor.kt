package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.OtelContextKeys
import io.embrace.android.embracesdk.internal.otel.state.SpanStateHolder
import io.embrace.android.embracesdk.internal.otel.state.StateProtectedReadWriteSpan
import io.embrace.android.embracesdk.internal.otel.state.VerboseReadableSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a [SpanProcessor] supplied by the SDK user so that it never sees spans that are private to
 * Embrace, sees nothing once [exportCheck] fails, cannot write reserved state keys, and receives
 * verbose state values when configured.
 */
internal class PrivateTelemetryFilteringSpanProcessor(
    private val delegate: SpanProcessor,
    private val stateV2Enabled: Boolean = false,
    private val verbose: Boolean = false,
    private val exportCheck: () -> Boolean,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        if (!shouldForward(span)) {
            return
        }
        if (!stateV2Enabled) {
            delegate.onStart(span, parentContext)
            return
        }
        val link = parentContext.get(OtelContextKeys.SPAN_START_STATE_LINK)
        val customerContext = link?.originalParentContext ?: parentContext
        val holder = if (verbose) link?.holder else null
        delegate.onStart(StateProtectedReadWriteSpan(span, holder), customerContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        if (!shouldForward(span)) {
            return
        }
        if (!stateV2Enabled) {
            delegate.onEnding(span)
            return
        }
        val holder = if (verbose) SpanStateHolder.currentEnding(span.spanContext.spanId) else null
        delegate.onEnding(StateProtectedReadWriteSpan(span, holder))
    }

    override fun onEnd(span: ReadableSpan) {
        if (!shouldForward(span)) {
            return
        }
        if (!stateV2Enabled || !verbose) {
            delegate.onEnd(span)
            return
        }
        val holder = SpanStateHolder.currentEnding(span.spanContext.spanId)
        val target = if (holder != null && holder.hasVerboseAttributes()) {
            VerboseReadableSpan(span, holder.buildEndedVerboseAttributes())
        } else {
            span
        }
        delegate.onEnd(target)
    }

    private fun shouldForward(span: ReadableSpan): Boolean = exportCheck() && !span.attributes.containsKey(PrivateSpan.key)
}
