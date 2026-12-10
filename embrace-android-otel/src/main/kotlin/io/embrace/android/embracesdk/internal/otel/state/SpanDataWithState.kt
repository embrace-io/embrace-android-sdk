package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * A copy of a span that shows each state's value among its attributes, for an app's own exporters and processors.
 * The span itself never carries the values.
 */
internal class SpanDataWithState(
    private val delegate: SpanData,
    private val link: SpanStateLink,
) : SpanData by delegate {

    override val attributes: Map<String, Any>
        get() = link.shownWith(delegate.attributes)
}
