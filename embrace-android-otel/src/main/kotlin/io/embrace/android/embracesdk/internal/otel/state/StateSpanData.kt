package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * Span data with its attributes replaced by [attributes], used to overlay state values for external exporters.
 */
internal class StateSpanData(
    private val delegate: SpanData,
    override val attributes: Map<String, Any>,
) : SpanData by delegate
