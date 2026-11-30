package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

/**
 * An exporter of log records that can give the copy stored for Embrace's payload and the record handed to an app's own log
 * exporters different attributes, and that can hand a record to the app's exporters alone.
 */
internal interface StampingLogExporter : InlineExporter<LogRecordData> {

    /**
     * Stores [log] with [payloadOnly] added to the stored copy alone, then runs [beforeExternalExport] and hands the record, as
     * it then stands, to the app's own log exporters. With [dropReserved] set, the stored copy also leaves out every attribute
     * of the record that is under the stem reserved for app state.
     */
    fun exportInline(
        log: ReadWriteLogRecord,
        payloadOnly: List<Attribute>,
        dropReserved: Boolean,
        beforeExternalExport: () -> Unit,
    ): OperationResultCode

    /**
     * Hands [log] to the app's own log exporters and stores nothing.
     */
    fun exportExternally(log: ReadableLogRecord)
}
