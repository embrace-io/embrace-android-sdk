package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

/**
 * Exports the given log record to a [LogSink]
 */
internal class DefaultLogRecordExporter(
    private val logSink: LogSink,
    private val externalExporters: List<LogRecordExporter>,
    private val exportCheck: () -> Boolean,
    private val externalExportDispatcher: ExternalExportDispatcher,
) : LogRecordExporter, StampingLogExporter {

    override fun exportStamped(
        log: ReadWriteLogRecord,
        embraceAttributes: List<Pair<String, String>>,
        dropStateKeys: Boolean,
        beforeExternal: (() -> Unit)?,
    ): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val result = logSink.storeLogs(listOf(log.toEmbracePayload(embraceAttributes, dropStateKeys)))
        // app exporters see the decorated record, so decorate only after Embrace's copy is stored
        beforeExternal?.invoke()
        if (result == StoreDataResult.SUCCESS) {
            dispatchExternally(log)
        }
        return when (result) {
            StoreDataResult.SUCCESS -> OperationResultCode.Success
            StoreDataResult.FAILURE -> OperationResultCode.Failure
        }
    }

    override fun exportExternally(log: ReadWriteLogRecord) {
        if (exportCheck()) {
            dispatchExternally(log)
        }
    }

    private fun dispatchExternally(log: ReadWriteLogRecord) {
        if (externalExporters.isNotEmpty()) {
            val snapshot = listOf(log.toLogRecordData())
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
 * Exports a log to Embrace's payload with attributes only Embrace's copy carries, and to the app's exporters with what the
 * record carries once [exportStamped]'s callback has run.
 */
internal interface StampingLogExporter : InlineExporter<LogRecordData> {

    fun exportStamped(
        log: ReadWriteLogRecord,
        embraceAttributes: List<Pair<String, String>>,
        dropStateKeys: Boolean,
        beforeExternal: (() -> Unit)?,
    ): OperationResultCode

    /**
     * Hands [log] to the app's exporters alone. It never reaches Embrace's payload.
     */
    fun exportExternally(log: ReadWriteLogRecord)
}
