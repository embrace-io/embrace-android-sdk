package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.opentelemetry.kotlin.logging.data.LogRecordData

fun LogRecordData.toEmbracePayload(): Log = toEmbracePayload(emptyList(), dropStateKeys = false)

/**
 * The copy of a log Embrace's payload stores, with [extra] attributes added to it. Where [dropStateKeys] is set, an
 * attribute the record carries under the state stem is left out: the SDK has not yet stamped the record, so any such
 * attribute is one the app set itself. A logged-at time on the record is always left out, since the SDK only ever adds
 * its own through [extra].
 */
fun LogRecordData.toEmbracePayload(extra: List<Pair<String, String>>, dropStateKeys: Boolean): Log {
    val isSpanContextValid = spanContext.isValid
    val attrs = ArrayList<Attribute>(attributes.size + extra.size)
    attributes.forEach { (key, value) ->
        if (key != AppStateKeys.OBSERVED_TIME && (!dropStateKeys || !AppStateKeys.isReservedForState(key))) {
            attrs.add(Attribute(key, value.toPayloadString()))
        }
    }
    extra.forEach { (key, value) -> attrs.add(Attribute(key, value)) }
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = attrs,
    )
}
