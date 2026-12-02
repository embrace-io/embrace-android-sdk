package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * The ended span an app's own span processor is handed in the verbose rendering, showing the span's state values beside its
 * own attributes.
 */
internal class StateReadableSpan(
    private val delegate: ReadableSpan,
    private val values: StateSpanValues,
) : ReadableSpan by delegate {

    override val attributes: Map<String, Any>
        get() = delegate.attributes + values.verboseAttributes()

    override fun toSpanData(): SpanData = StateSpanData(delegate.toSpanData(), values.verboseAttributes())
}
