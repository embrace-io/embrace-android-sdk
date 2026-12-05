package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * The processors and exporters an app has added, as one reading found them. Everything that is built for them, and
 * every decision that depends on which of them there are, uses this one list, which keeps the pipeline and those
 * decisions consistent with each other. Receivers registered later are ignored.
 */
internal class AppReceivers(externalConfig: ExternalOtelConfig) {
    val spanProcessors: List<SpanProcessor> = externalConfig.getSpanProcessors().toList()
    val spanExporters: List<SpanExporter> = externalConfig.getSpanExporters().toList()
    val logProcessors: List<LogRecordProcessor> = externalConfig.getLogRecordProcessors().toList()
    val logExporters: List<LogRecordExporter> = externalConfig.getLogExporters().toList()

    val receivesLogs: Boolean = logProcessors.isNotEmpty() || logExporters.isNotEmpty()
    val receivesSpans: Boolean = spanProcessors.isNotEmpty() || spanExporters.isNotEmpty()
}
