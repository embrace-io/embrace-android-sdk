package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * Where the SDK's log processor sends a record. Most records go to Embrace's store and to the app's exporters as they
 * are. The two can also be served apart, for a record whose copy for Embrace differs from what the app is handed, and
 * for a record that only the app is meant to get.
 */
interface LogRecordExport : InlineExporter<LogRecordData> {

    /**
     * Stores [copy] as what Embrace is sent of a record.
     */
    fun storeEmbraceCopy(copy: Log): StoreDataResult

    /**
     * Hands [record], as it is now, to the app's log exporters and to nothing of Embrace's.
     */
    fun exportToApp(record: LogRecordData)
}
