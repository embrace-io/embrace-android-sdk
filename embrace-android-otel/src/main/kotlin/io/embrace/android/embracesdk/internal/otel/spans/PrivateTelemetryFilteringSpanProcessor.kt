package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.ReadableSpanWithState
import io.embrace.android.embracesdk.internal.otel.state.SpanStateLinker
import io.embrace.android.embracesdk.internal.otel.state.StemGuardedSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a [SpanProcessor] supplied by the SDK user so that it never sees spans that are private to Embrace,
 * and sees nothing at all once [exportCheck] fails.
 *
 * Where state is journaled, [stateLinker] is set, and the processor is handed a span it cannot write the SDK's
 * link to state on, which shows each state's value where the app is shown them.
 */
internal class PrivateTelemetryFilteringSpanProcessor(
    private val delegate: SpanProcessor,
    private val stateLinker: SpanStateLinker?,
    private val exportCheck: () -> Boolean,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        if (shouldForward(span)) {
            delegate.onStart(writable(span), parentContext)
        }
    }

    override fun onEnding(span: ReadWriteSpan) {
        if (shouldForward(span)) {
            delegate.onEnding(writable(span))
        }
    }

    override fun onEnd(span: ReadableSpan) {
        if (shouldForward(span)) {
            // a span that has ended cannot be written to, so it is wrapped only where it shows values
            val link = stateLinker?.handedOver()
            delegate.onEnd(if (link == null) span else ReadableSpanWithState(span, link))
        }
    }

    private fun writable(span: ReadWriteSpan): ReadWriteSpan =
        if (stateLinker == null) span else StemGuardedSpan(span, stateLinker.handedOver())

    private fun shouldForward(span: ReadableSpan): Boolean = exportCheck() && !span.attributes.containsKey(PrivateSpan.key)
}
