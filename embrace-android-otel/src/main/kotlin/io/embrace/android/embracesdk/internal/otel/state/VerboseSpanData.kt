package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * Read-only [SpanData] wrapper that exposes verbose state attributes to external exporters without
 * writing them onto the underlying span or Embrace's stored payload.
 */
internal class VerboseSpanData(
    private val delegate: SpanData,
    private val verboseAttributes: Map<String, Any>,
) : SpanData by delegate {

    override val attributes: Map<String, Any> by lazy {
        val base = delegate.attributes
        LinkedHashMap<String, Any>(base.size + verboseAttributes.size).apply {
            putAll(base)
            putAll(verboseAttributes)
        }
    }
}
