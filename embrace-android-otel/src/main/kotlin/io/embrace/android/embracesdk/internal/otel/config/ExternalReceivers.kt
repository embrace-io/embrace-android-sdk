package io.embrace.android.embracesdk.internal.otel.config

import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * A point-in-time copy of the processors and exporters registered by the app. The pipeline and every decision that
 * depends on which receivers exist use the same copy, which keeps them consistent with each other.
 */
class ExternalReceivers(
    val spanExporters: List<SpanExporter>,
    val spanProcessors: List<SpanProcessor>,
    val logExporters: List<LogRecordExporter>,
    val logRecordProcessors: List<LogRecordProcessor>,
) {
    val receivesLogs: Boolean get() = logExporters.isNotEmpty() || logRecordProcessors.isNotEmpty()

    val receivesSpans: Boolean get() = spanExporters.isNotEmpty() || spanProcessors.isNotEmpty()
}
