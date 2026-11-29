package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.state.StateLogStamp
import io.embrace.android.embracesdk.internal.payload.Attribute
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
) : LogRecordExporter, InlineExporter<LogRecordData>, StateAwareLogExporter {

    override fun exportStamped(log: ReadWriteLogRecord, stamp: StateLogStamp) {
        if (!exportCheck()) {
            return
        }
        val payload = log.toEmbracePayload().let { stored ->
            stored.copy(
                attributes = stored.attributes.orEmpty().filterNot { it.key in stamp.embraceRemoved || it.key in stamp.embraceAdded } +
                    stamp.embraceAdded.map { (key, value) -> Attribute(key, value) },
            )
        }
        val result = logSink.storeLogs(listOf(payload))
        stamp.applyToRecord(log)
        if (result == StoreDataResult.SUCCESS && externalExporters.isNotEmpty()) {
            val snapshot = listOf(log.toLogRecordData())
            externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
        }
    }

    override fun exportExternallyOnly(log: ReadWriteLogRecord) {
        if (!exportCheck() || externalExporters.isEmpty()) {
            return
        }
        val snapshot = listOf(log.toLogRecordData())
        externalExportDispatcher.dispatch(externalExporters) { it.export(snapshot) }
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
