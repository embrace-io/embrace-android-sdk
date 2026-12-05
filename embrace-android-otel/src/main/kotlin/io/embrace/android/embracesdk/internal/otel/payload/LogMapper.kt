package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

fun LogRecordData.toEmbracePayload(): Log {
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attributes.map { (key, value) -> Attribute(key, value.toPayloadString()) },
    )
}

/**
 * Embrace's copy of this log, leaving out every attribute whose key [omits] and adding [additions] after the log's own.
 */
fun LogRecordData.toEmbracePayload(omits: (String) -> Boolean, additions: List<Attribute>): Log {
    val isSpanContextValid = spanContext.isValid
    val kept = ArrayList<Attribute>(attributes.size + additions.size)
    attributes.forEach { (key, value) ->
        if (!omits(key)) {
            kept.add(Attribute(key, value.toPayloadString()))
        }
    }
    kept.addAll(additions)
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = kept,
    )
}
