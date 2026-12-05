package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * Embrace's copy of the record, with what [stamp] adds to it and without what [stamp] leaves out of it. The
 * attributes are copied once, into a list with room for the stamp.
 */
internal fun LogRecordData.toEmbracePayload(stamp: LogStamp): Log {
    val recordAttributes = attributes
    val copied = ArrayList<Attribute>(recordAttributes.size + STAMP_ATTRIBUTES)
    for ((key, value) in recordAttributes) {
        if (!stamp.leavesOut(key)) {
            copied.add(Attribute(key, value.toPayloadString()))
        }
    }
    stamp.addTo(copied)
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = copied,
    )
}

private const val STAMP_ATTRIBUTES = 3
