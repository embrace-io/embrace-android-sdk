package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

fun LogRecordData.toEmbracePayload(): Log = toEmbracePayload(attributes.map { (key, value) -> Attribute(key, value.toPayloadString()) })

/**
 * The payload of a record whose copy for Embrace does not carry the record's own attributes as they are: those under
 * [leftOut] keys are not copied, and [added] come after the rest.
 */
fun LogRecordData.toEmbracePayload(leftOut: Collection<String>, added: List<Attribute>): Log {
    val own = attributes
    val copied = ArrayList<Attribute>(own.size + added.size)
    own.forEach { (key, value) ->
        if (key !in leftOut) {
            copied += Attribute(key, value.toPayloadString())
        }
    }
    copied += added
    return toEmbracePayload(copied)
}

private fun LogRecordData.toEmbracePayload(attributes: List<Attribute>): Log {
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attributes,
    )
}
