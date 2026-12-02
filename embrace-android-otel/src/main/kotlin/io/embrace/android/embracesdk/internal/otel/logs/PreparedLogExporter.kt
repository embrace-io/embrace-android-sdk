package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * Exports a log record whose copy for the SDK's own payload was put together by the caller, because that copy and what the
 * app's receivers get are not the same.
 */
internal interface PreparedLogExporter {

    /**
     * Stores [sdkCopy] in the SDK's sink unless export is off, then runs [beforeExternal], then hands [record] to the app's
     * exporters if the copy was stored. [beforeExternal] runs exactly once, also when nothing was stored or storing threw.
     */
    fun exportPrepared(record: LogRecordData, sdkCopy: Log, beforeExternal: () -> Unit): OperationResultCode

    /**
     * Hands [record] to the app's exporters and stores nothing in the SDK's sink.
     */
    fun exportToAppOnly(record: LogRecordData)
}
