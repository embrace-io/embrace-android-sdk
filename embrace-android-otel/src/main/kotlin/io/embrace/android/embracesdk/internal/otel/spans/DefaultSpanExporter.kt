package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.state.StateOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.StateSpanData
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
    private val stateConfig: StateOtelConfig? = null,
) : SpanExporter, InlineExporter<SpanData> {

    override fun exportInline(telemetry: List<SpanData>): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = spanRepository.storeCompletedOtelSpans(telemetry.map(SpanData::toEmbracePayload))

        if (result == StoreDataResult.SUCCESS && externalExporters.isNotEmpty()) {
            val exported = withVerboseStateValues(telemetry)
            externalExportDispatcher.dispatch(externalExporters) { it.export(exported) }
        }

        return when (result) {
            StoreDataResult.SUCCESS -> OperationResultCode.Success
            StoreDataResult.FAILURE -> OperationResultCode.Failure
        }
    }

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode = exportInline(telemetry)

    /**
     * Wraps exported spans with verbose state values for app exporters only. The values come from the span ending on this
     * thread.
     */
    private fun withVerboseStateValues(telemetry: List<SpanData>): List<SpanData> {
        if (stateConfig?.verbose != true) {
            return telemetry
        }
        val values = stateConfig.endingSpanValues.current() ?: return telemetry
        return telemetry.map { StateSpanData(it, values.verboseAttributes()) }
    }

    override suspend fun forceFlush(): OperationResultCode {
        externalExportDispatcher.awaitPendingExports()
        return OperationResultCode.Success
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
