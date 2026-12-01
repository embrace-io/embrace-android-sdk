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
) : LogRecordExporter, InlineExporter<LogRecordData>, LogExporterWithCopy {

    override fun exportWithCopy(
        log: LogRecordData,
        embraceCopy: (Log) -> Log,
        beforeExternal: () -> Unit,
    ): OperationResultCode {
        if (!exportCheck()) {
            beforeExternal()
            return OperationResultCode.Success
        }
        val result = logSink.storeLogs(listOf(embraceCopy(log.toEmbracePayload())))
        // the app's own processors see the record whether or not Embrace's copy could be stored
        beforeExternal()
        if (result != StoreDataResult.SUCCESS) {
            return OperationResultCode.Failure
        }
        forward(log)
        return OperationResultCode.Success
    }

    override fun forwardOnly(log: LogRecordData) {
        if (exportCheck()) {
            forward(log)
        }
    }

    private fun forward(log: LogRecordData) {
        if (externalExporters.isNotEmpty()) {
            val snapshot = listOf((log as? ReadableLogRecord)?.toLogRecordData() ?: log)
            externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
        }
    }

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = logSink.storeLogs(telemetry.map(LogRecordData::toEmbracePayload))

        if (result == StoreDataResult.SUCCESS && externalExporters.isNotEmpty()) {
            val snapshot = telemetry.map { (it as? ReadableLogRecord)?.toLogRecordData() ?: it }
            externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
        }

        return when (result) {
            StoreDataResult.SUCCESS -> OperationResultCode.Success
            StoreDataResult.FAILURE -> OperationResultCode.Failure
        }
    }

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = exportInline(telemetry)

    override suspend fun forceFlush(): OperationResultCode {
        externalExportDispatcher.awaitPendingExports()
        return OperationResultCode.Success
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * A log exporter that stores a copy of a record for Embrace's payload which can differ from the record an app's own exporters
 * receive.
 */
interface LogExporterWithCopy {

    /**
     * Stores [embraceCopy] of [log] in Embrace's sink, then runs [beforeExternal] and hands the record to the app's exporters.
     */
    fun exportWithCopy(log: LogRecordData, embraceCopy: (Log) -> Log, beforeExternal: () -> Unit): OperationResultCode

    /**
     * Hands [log] to the app's exporters only. Nothing is stored for Embrace's payload.
     */
    fun forwardOnly(log: LogRecordData)
}
