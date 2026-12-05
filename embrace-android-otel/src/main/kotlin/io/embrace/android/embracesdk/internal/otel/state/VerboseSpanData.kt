package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * A span's data with the verbose rendering's [values] added to its attributes, for an app's own exporters and processors alone.
 */
internal class VerboseSpanData(
    private val delegate: SpanData,
    private val values: Map<String, Any>,
) : SpanData by delegate {

    override val attributes: Map<String, Any>
        get() = delegate.attributes + values
}
