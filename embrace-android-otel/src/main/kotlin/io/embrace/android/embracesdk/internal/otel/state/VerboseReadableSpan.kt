package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Read-only [ReadableSpan] wrapper handed to external span processors in `onEnd` for the verbose
 * rendering when the ended span carries verbose state attributes.
 */
internal class VerboseReadableSpan(
    private val delegate: ReadableSpan,
    private val verboseAttributes: Map<String, Any>,
) : ReadableSpan by delegate {

    override val attributes: Map<String, Any> by lazy {
        val base = delegate.attributes
        LinkedHashMap<String, Any>(base.size + verboseAttributes.size).apply {
            putAll(base)
            putAll(verboseAttributes)
        }
    }

    override fun toSpanData(): SpanData = VerboseSpanData(delegate.toSpanData(), verboseAttributes)
}
