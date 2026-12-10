package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * The span an app's own processor is handed once the span has ended, where each state's value is shown on a span.
 * The values are among its attributes, and among those of any copy taken of it.
 */
internal class ReadableSpanWithState(
    private val delegate: ReadableSpan,
    private val link: SpanStateLink,
) : ReadableSpan by delegate {

    override val attributes: Map<String, Any>
        get() = link.shownWith(delegate.attributes)

    override fun toSpanData(): SpanData = SpanDataWithState(delegate.toSpanData(), link)
}
