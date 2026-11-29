package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.otel.state.StateDecoratedSpanData
import io.embrace.android.embracesdk.internal.otel.state.isStateKey
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter

/**
 * Exports the given completed span to the given [SpanRepository] as well as any configured external exporter
 */
internal class DefaultSpanExporter(
    private val spanRepository: SpanRepository,
    private val externalExporters: List<SpanExporter>,
    private val exportCheck: () -> Boolean,
    private val externalExportDispatcher: ExternalExportDispatcher,
    private val stateCapture: OtelStateCapture? = null,
) : SpanExporter, InlineExporter<SpanData> {

    override fun exportInline(telemetry: List<SpanData>): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = spanRepository.storeCompletedOtelSpans(telemetry.map(::embraceCopy))

        if (result == StoreDataResult.SUCCESS && externalExporters.isNotEmpty()) {
            // Embrace's payload is stored without verbose values; only app exporters receive them
            val forApp = stateCapture?.takeIf { it.verboseSpans }?.let { capture ->
                telemetry.map { span ->
                    capture.verboseValues(span.spanContext.spanId)?.let { StateDecoratedSpanData(span, it.attributes()) } ?: span
                }
            } ?: telemetry
            externalExportDispatcher.dispatch(externalExporters) { it.export(forApp) }
        }

        return when (result) {
            StoreDataResult.SUCCESS -> OperationResultCode.Success
            StoreDataResult.FAILURE -> OperationResultCode.Failure
        }
    }

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode = exportInline(telemetry)

    /**
     * The copy Embrace's payload stores. While state is recorded, an attribute under the state prefix that something other
     * than the SDK wrote on the span, such as an app's span processor, is left out; the SDK's own two numbers stay.
     */
    private fun embraceCopy(span: SpanData): Span {
        val payload = span.toEmbracePayload()
        if (stateCapture == null) {
            return payload
        }
        val attrs = payload.attributes ?: return payload
        if (attrs.none { it.key?.let(::isForeignStateKey) == true }) {
            return payload
        }
        return payload.copy(attributes = attrs.filterNot { it.key?.let(::isForeignStateKey) == true })
    }

    private fun isForeignStateKey(key: String): Boolean =
        isStateKey(key) && key != AppStateKeys.SEQ && key != AppStateKeys.END_SEQ

    override suspend fun forceFlush(): OperationResultCode {
        externalExportDispatcher.awaitPendingExports()
        return OperationResultCode.Success
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
