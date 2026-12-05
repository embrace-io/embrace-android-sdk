package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayloadWithState
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

/**
 * Exports the given log record to a [LogSink] and any external [LogRecordExporter]s.
 */
internal class DefaultLogRecordExporter(
    private val logSink: LogSink,
    private val externalExporters: List<LogRecordExporter>,
    private val exportCheck: () -> Boolean,
    private val externalExportDispatcher: ExternalExportDispatcher,
) : LogRecordExporter, InlineExporter<LogRecordData> {

    /**
     * Stores Embrace's copy of [log] into [logSink] with optional observed-time and packed state
     * attributes applied solely to Embrace's copy. Returns whether storing succeeded.
     */
    fun storeForEmbrace(
        log: LogRecordData,
        observedTimeAttr: String?,
        snapshot: StateSnapshot?,
        deadStamp: DeadProcessStateStamp?,
        stripAppStateStem: Boolean,
    ): Boolean {
        if (!exportCheck()) {
            return false
        }
        val payload = log.toEmbracePayloadWithState(
            observedTimeAttr = observedTimeAttr,
            snapshot = snapshot,
            deadStamp = deadStamp,
            stripAppStateStem = stripAppStateStem,
        )
        return logSink.storeLogs(listOf(payload)) == StoreDataResult.SUCCESS
    }

    /**
     * Dispatches [log] to external exporters only, without storing in [logSink].
     */
    fun exportToExternal(log: LogRecordData) {
        if (!exportCheck() || externalExporters.isEmpty()) {
            return
        }
        val snapshot = listOf((log as? ReadableLogRecord)?.toLogRecordData() ?: log)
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
