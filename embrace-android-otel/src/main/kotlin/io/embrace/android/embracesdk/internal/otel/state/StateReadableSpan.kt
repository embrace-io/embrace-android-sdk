package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * An ended span as passed to an app-registered span processor in verbose mode: the span's own
 * attributes plus state values, available while the processor retains this object.
 */
internal class StateReadableSpan(
    private val delegate: ReadableSpan,
    private val values: SpanStateValues,
) : ReadableSpan by delegate {

    override val attributes: Map<String, Any> get() = values.addTo(delegate.attributes)

    override fun toSpanData(): SpanData = delegate.toSpanData().let { StateSpanData(it, values.addTo(it.attributes)) }
}
