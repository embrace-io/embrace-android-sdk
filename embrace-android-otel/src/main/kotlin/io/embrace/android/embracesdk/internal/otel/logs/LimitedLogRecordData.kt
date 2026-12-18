package io.embrace.android.embracesdk.internal.otel.logs

import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * A log record as exported: [delegate] without the attributes Embrace's limits dropped ([removed]) and with those they
 * changed or added ([written]), as they were when it was made.
 */
internal class LimitedLogRecordData(
    private val delegate: LogRecordData,
    removed: Set<String>,
    written: Map<String, Any>,
) : LogRecordData by delegate {
    override val attributes: Map<String, Any> = delegate.attributes.filterKeys { it !in removed } + written
}
