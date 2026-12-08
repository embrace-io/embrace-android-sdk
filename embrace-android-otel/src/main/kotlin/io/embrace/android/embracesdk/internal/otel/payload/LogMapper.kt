package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.logging.data.LogRecordData

fun LogRecordData.toEmbracePayload(): Log {
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        // OTLP's rule for formats with one timestamp: the observed time stands in when the source time is
        // missing, and 0 means missing
        timeUnixNano = timestamp?.takeIf { it != 0L } ?: observedTimestamp?.takeIf { it != 0L },
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attributes.map { (key, value) -> Attribute(key, value.toPayloadString()) },
    )
}
