package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

/**
 * Exports the given log record to a [LogSink]
 */
internal class DefaultLogRecordExporter(
    private val logSink: LogSink,
    private val externalExporters: List<LogRecordExporter>,
    private val exportCheck: () -> Boolean,
    private val externalExportDispatcher: ExternalExportDispatcher,
) : LogRecordExporter, InlineExporter<LogRecordData>, PreparedLogExporter {

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = logSink.storeLogs(telemetry.map(LogRecordData::toEmbracePayload))

        if (result == StoreDataResult.SUCCESS) {
            exportExternally(telemetry)
        }
        return result.toResultCode()
    }

    override fun exportPrepared(record: LogRecordData, sdkCopy: Log, beforeExternal: () -> Unit): OperationResultCode {
        // with export off nothing of the app's is handed the record, so there is no one to prepare it for
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = try {
            logSink.storeLogs(listOf(sdkCopy))
        } finally {
            // run only now, so that nothing added for the app's receivers can be in the copy just stored, and run even
            // if storing threw: the record still goes on to the app's own processors
            beforeExternal()
        }
        if (result == StoreDataResult.SUCCESS) {
            exportExternally(listOf(record))
        }
        return result.toResultCode()
    }

    override fun exportToAppOnly(record: LogRecordData) {
        if (exportCheck()) {
            exportExternally(listOf(record))
        }
    }

    private fun exportExternally(telemetry: List<LogRecordData>) {
        if (externalExporters.isNotEmpty()) {
            val snapshot = telemetry.map { (it as? ReadableLogRecord)?.toLogRecordData() ?: it }
            externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
        }
    }

    private fun StoreDataResult.toResultCode(): OperationResultCode = when (this) {
        StoreDataResult.SUCCESS -> OperationResultCode.Success
        StoreDataResult.FAILURE -> OperationResultCode.Failure
    }

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = exportInline(telemetry)

    override suspend fun forceFlush(): OperationResultCode {
        externalExportDispatcher.awaitPendingExports()
        return OperationResultCode.Success
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
