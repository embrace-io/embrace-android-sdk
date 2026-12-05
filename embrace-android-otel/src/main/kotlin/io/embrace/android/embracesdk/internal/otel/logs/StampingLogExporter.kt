package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Exports logs to the SDK's own sink and the app's exporters, including logs that carry more than what was set on them.
 */
interface StampingLogExporter : InlineExporter<LogRecordData> {

    /**
     * Stores Embrace's copy of [log] with what [stamp] adds and leaves out, puts the plain form on the record, and hands the record
     * to the app's exporters once the copy is stored.
     */
    fun exportStamped(log: ReadWriteLogRecord, stamp: LogStamp): OperationResultCode

    /**
     * Hands [log], a record made for an app's own exporters alone, to them, with no copy kept for Embrace.
     */
    fun exportToAppOnly(log: ReadWriteLogRecord): OperationResultCode
}
