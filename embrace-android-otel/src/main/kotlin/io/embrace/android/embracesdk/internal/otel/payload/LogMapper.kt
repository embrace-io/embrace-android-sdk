package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * The copy of a log record that is stored for delivery. One key is never copied from the record's own attributes: the one the
 * SDK uses to say when a log was handled. Only the SDK puts a value under it in the stored copy, and it does so after this.
 */
fun LogRecordData.toEmbracePayload(): Log {
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attributes.toStoredAttributes(),
    )
}

private fun Map<String, Any>.toStoredAttributes(): List<Attribute> {
    val stored = ArrayList<Attribute>(size)
    for ((key, value) in this) {
        if (key != StateAttributes.OBSERVED_TIME) {
            stored.add(Attribute(key, value.toPayloadString()))
        }
    }
    return stored
}
