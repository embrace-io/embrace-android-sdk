package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

/**
 * The copy of this record that is stored for Embrace's payload. [embraceOnly] is added to the copy alone, after the
 * record's own attributes, so the record itself and anything else that reads it never carries it.
 */
fun LogRecordData.toEmbracePayload(embraceOnly: List<Attribute> = emptyList()): Log {
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attributes.map { (key, value) -> Attribute(key, value.toPayloadString()) }.let { own ->
            if (embraceOnly.isEmpty()) own else own + embraceOnly
        },
    )
}
