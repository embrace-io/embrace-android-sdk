package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

/**
 * Exports log records on the calling thread, to Embrace's store and to the exporters an app added. Embrace's copy
 * of a record and what an app's exporters are handed can differ, so each can be exported apart from the other.
 */
interface LogRecordInlineExporter : InlineExporter<LogRecordData> {

    /**
     * Stores [embraceCopy] as Embrace's copy of [record], then runs [afterStore], and only then hands the record to
     * the app's exporters, so that they get what [afterStore] put on it. [afterStore] runs whatever became of the
     * store, though the app's exporters are still only handed a record whose copy was stored.
     */
    fun exportInline(record: ReadWriteLogRecord, embraceCopy: Log, afterStore: () -> Unit): OperationResultCode

    /**
     * Hands [record] to the app's exporters and to nothing of Embrace's.
     */
    fun exportToApp(record: ReadableLogRecord)
}
