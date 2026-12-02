package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * Exports a log in two steps, so a processor can store a copy for Embrace that differs from the record and then change the
 * record before an app's own exporters are handed it.
 */
interface StagedLogRecordExporter : InlineExporter<LogRecordData> {

    /**
     * Stores [copy] in the SDK's sink as Embrace's copy of a log. Returns null when exporting is disabled.
     */
    fun storeEmbraceCopy(copy: Log): StoreDataResult?

    /**
     * Hands a copy of each of [records] to the app's own exporters, and never to Embrace's sink.
     */
    fun exportToAppExporters(records: List<LogRecordData>)
}
