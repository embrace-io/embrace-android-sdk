package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

fun LogRecordData.toEmbracePayload(): Log =
    toEmbracePayload(attributes.map { (key, value) -> Attribute(key, value.toPayloadString()) })

/**
 * The record as a payload whose attributes are [attributes], for a caller that adds to the record's own or leaves some out.
 */
internal fun LogRecordData.toEmbracePayload(attributes: List<Attribute>): Log {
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
