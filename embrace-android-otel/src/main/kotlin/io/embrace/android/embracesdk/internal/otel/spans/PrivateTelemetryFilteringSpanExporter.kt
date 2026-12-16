package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.export.withoutPrivateAttributes
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter

/**
 * Wraps a [SpanExporter] supplied by the SDK user so that it never sees spans or span attributes that are
 * private to Embrace.
 */
internal class PrivateTelemetryFilteringSpanExporter(
    private val delegate: SpanExporter,
) : SpanExporter by delegate {

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode {
        val publicSpans = telemetry.mapNotNull { it.toPublicSpan() }
        return if (publicSpans.isEmpty()) OperationResultCode.Success else delegate.export(publicSpans)
    }

    private fun SpanData.toPublicSpan(): SpanData? {
        val original = attributes
        if (original.containsKey(PrivateSpan.key)) {
            return null
        }
        val filtered = original.withoutPrivateAttributes()
        return if (filtered === original) this else PublicSpanData(this, filtered)
    }

    private class PublicSpanData(
        delegate: SpanData,
        override val attributes: Map<String, Any>,
    ) : SpanData by delegate
}
