package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.internal.api.OTelApi
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * The deprecated OTel config calls are handled by the dispatcher before start, so they are no-ops here.
 */
internal class OTelApiDelegate(
    private val otelSdkWrapper: Lazy<OtelSdkWrapper>,
) : OTelApi {

    override fun getOpenTelemetry(): OpenTelemetry =
        otelSdkWrapper.value.openTelemetryKotlin

    @Deprecated("Configure in Embrace.start(context) { otel { addSpanExporter(...) } } instead.")
    override fun addSpanExporter(spanExporter: SpanExporter) {
    }

    @Deprecated("Configure in Embrace.start(context) { otel { addSpanProcessor(...) } } instead.")
    override fun addSpanProcessor(spanProcessor: SpanProcessor) {
    }

    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordExporter(...) } } instead.")
    override fun addLogRecordExporter(logRecordExporter: LogRecordExporter) {
    }

    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordProcessor(...) } } instead.")
    override fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor) {
    }

    @Deprecated("Configure in Embrace.start(context) { otel { setResourceAttribute(...) } } instead.")
    override fun setResourceAttribute(key: String, value: String) {
    }
}
