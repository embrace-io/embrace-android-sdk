package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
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

    override fun exportInline(
        log: ReadWriteLogRecord,
        payloadOnly: List<Attribute>,
        dropReserved: Boolean,
        beforeExternalExport: () -> Unit,
    ): OperationResultCode {
        if (!exportCheck()) {
            return OperationResultCode.Success
        }
        val mapped = log.toEmbracePayload()
        val own = mapped.attributes.orEmpty()
        // nothing an app put under the reserved stem is stored
        val kept = if (dropReserved && own.any { StateAttributes.isUnderStem(it.key.orEmpty()) }) {
            own.filterNot { StateAttributes.isUnderStem(it.key.orEmpty()) }
        } else {
            own
        }
        val result = logSink.storeLogs(listOf(mapped.copy(attributes = if (payloadOnly.isEmpty()) kept else kept + payloadOnly)))

        // the stored copy is complete, so what is only meant for the app's own receivers can go on the record now
        beforeExternalExport()
        if (result == StoreDataResult.SUCCESS && externalExporters.isNotEmpty()) {
            val snapshot = listOf(log.toLogRecordData())
            externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
        }

        return when (result) {
            StoreDataResult.SUCCESS -> OperationResultCode.Success
            StoreDataResult.FAILURE -> OperationResultCode.Failure
        }
    }

    override fun exportExternally(log: ReadableLogRecord) {
        if (!exportCheck() || externalExporters.isEmpty()) {
            return
        }
        val snapshot = listOf(log.toLogRecordData())
        externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
    }

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = exportInline(telemetry)

    override suspend fun forceFlush(): OperationResultCode {
        externalExportDispatcher.awaitPendingExports()
        return OperationResultCode.Success
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
