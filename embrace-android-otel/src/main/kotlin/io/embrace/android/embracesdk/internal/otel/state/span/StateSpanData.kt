package io.embrace.android.embracesdk.internal.otel.state.span

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * A finished span as the app's exporters are given it where state values are shown: the span's own data with the values
 * added to its attributes.
 */
internal class StateSpanData(
    private val data: SpanData,
    private val link: SpanStateLink,
) : SpanData by data {

    override val attributes: Map<String, Any>
        get() = link.addValuesTo(data.attributes)
}
