package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.annotation.InternalApi
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor

/**
 * Methods that enable integration with the the large OTel ecosystem through standard OTel APIs and concepts. OTel
 * exporters, processors and resource attributes are configured through `Embrace.start()`.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface OTelApi {

    /**
     * Returns an [OpenTelemetry] instance that uses the API from opentelemetry-kotlin. This API
     * is currently experimental and is subject to breaking change without warning.
     */
    public fun getOpenTelemetry(): OpenTelemetry

    /**
     * Returns an [OpenTelemetry] instance that uses the API from opentelemetry-kotlin.
     */
    @Deprecated("Use getOpenTelemetry() instead.", ReplaceWith("getOpenTelemetry()"))
    public fun getOpenTelemetryKotlin(): OpenTelemetry = getOpenTelemetry()

    /**
     * Adds a [SpanExporter]. Ignored if called after the SDK has started.
     */
    @Deprecated("Configure in Embrace.start(context) { otel { addSpanExporter(...) } } instead.")
    public fun addSpanExporter(spanExporter: SpanExporter)

    /**
     * Adds a [SpanProcessor]. Ignored if called after the SDK has started.
     */
    @Deprecated("Configure in Embrace.start(context) { otel { addSpanProcessor(...) } } instead.")
    public fun addSpanProcessor(spanProcessor: SpanProcessor)

    /**
     * Adds a [LogRecordExporter]. Ignored if called after the SDK has started.
     */
    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordExporter(...) } } instead.")
    public fun addLogRecordExporter(logRecordExporter: LogRecordExporter)

    /**
     * Adds a [LogRecordProcessor]. Ignored if called after the SDK has started.
     */
    @Deprecated("Configure in Embrace.start(context) { otel { addLogRecordProcessor(...) } } instead.")
    public fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor)

    /**
     * Sets an attribute on the OTel resource. Ignored if called after the SDK has started.
     */
    @Deprecated("Configure in Embrace.start(context) { otel { setResourceAttribute(...) } } instead.")
    public fun setResourceAttribute(key: String, value: String)
}
