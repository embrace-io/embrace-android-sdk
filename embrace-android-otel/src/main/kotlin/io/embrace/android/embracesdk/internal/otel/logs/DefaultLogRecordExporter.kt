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
        // what the SDK writes itself replaces anything the app put under the same key
        val writesLoggedAt = payloadOnly.isNotEmpty() && payloadOnly[0].key == StateAttributes.OBSERVED_TIME
        val kept = if (own.any { isReplaced(it.key.orEmpty(), dropReserved, writesLoggedAt) }) {
            own.filterNot { isReplaced(it.key.orEmpty(), dropReserved, writesLoggedAt) }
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

    private fun isReplaced(key: String, dropReserved: Boolean, writesLoggedAt: Boolean): Boolean =
        (dropReserved && StateAttributes.isUnderStem(key)) || (writesLoggedAt && key == StateAttributes.OBSERVED_TIME)
}
