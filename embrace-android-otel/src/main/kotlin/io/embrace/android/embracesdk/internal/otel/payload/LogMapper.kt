package io.embrace.android.embracesdk.internal.otel.payload

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.StateValidation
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

internal fun LogRecordData.toEmbracePayloadWithState(
    observedTimeAttr: String?,
    snapshot: StateSnapshot?,
    deadStamp: DeadProcessStateStamp?,
    stripAppStateStem: Boolean,
): Log {
    val attrs = attributes
    val needsModification = hasStateAdditions(observedTimeAttr, snapshot, deadStamp) ||
        hasKeysToStrip(attrs, stripAppStateStem)
    if (!needsModification) {
        return toEmbracePayload()
    }

    val payloadAttrs = buildPayloadAttributes(attrs, observedTimeAttr, snapshot, deadStamp, stripAppStateStem)
    val isSpanContextValid = spanContext.isValid
    return Log(
        traceId = if (isSpanContextValid) spanContext.traceId else null,
        spanId = if (isSpanContextValid) spanContext.spanId else null,
        timeUnixNano = timestamp,
        severityNumber = severityNumber?.ordinal,
        severityText = severityText,
        body = body?.toPayloadString(),
        attributes = payloadAttrs,
    )
}

private fun hasStateAdditions(
    observedTimeAttr: String?,
    snapshot: StateSnapshot?,
    deadStamp: DeadProcessStateStamp?,
): Boolean = observedTimeAttr != null || snapshot != null || deadStamp != null

private fun hasKeysToStrip(attrs: Map<String, Any>, stripAppStateStem: Boolean): Boolean =
    attrs.containsKey(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO) ||
        (stripAppStateStem && hasReservedAppStateKey(attrs))

private fun buildPayloadAttributes(
    attrs: Map<String, Any>,
    observedTimeAttr: String?,
    snapshot: StateSnapshot?,
    deadStamp: DeadProcessStateStamp?,
    stripAppStateStem: Boolean,
): List<Attribute> {
    val extraCapacity = extraAttributeCount(observedTimeAttr, snapshot, deadStamp)
    val payloadAttrs = ArrayList<Attribute>(attrs.size + extraCapacity)
    for ((key, value) in attrs) {
        if (!shouldStripAttribute(key, stripAppStateStem)) {
            payloadAttrs.add(Attribute(key, value.toPayloadString()))
        }
    }
    if (observedTimeAttr != null) {
        payloadAttrs.add(Attribute(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO, observedTimeAttr))
    }
    appendStateAttributes(payloadAttrs, snapshot, deadStamp)
    return payloadAttrs
}

private fun extraAttributeCount(
    observedTimeAttr: String?,
    snapshot: StateSnapshot?,
    deadStamp: DeadProcessStateStamp?,
): Int {
    var count = if (observedTimeAttr != null) 1 else 0
    if (snapshot != null && !snapshot.isEmpty) {
        count += 2
    } else if (deadStamp != null && deadStamp.entries.isNotEmpty()) {
        count += 2 + deadStamp.staleStates.size
    }
    return count
}

private fun shouldStripAttribute(key: String, stripAppStateStem: Boolean): Boolean =
    key == StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO ||
        (stripAppStateStem && StateValidation.isReservedAppStateAttributeKey(key))

private fun appendStateAttributes(
    payloadAttrs: MutableList<Attribute>,
    snapshot: StateSnapshot?,
    deadStamp: DeadProcessStateStamp?,
) {
    if (snapshot != null && !snapshot.isEmpty) {
        val (packedAttr, seqAttr) = snapshot.embracePayloadAttributes()
        payloadAttrs.add(packedAttr)
        payloadAttrs.add(seqAttr)
    } else if (deadStamp != null && deadStamp.entries.isNotEmpty()) {
        payloadAttrs.add(Attribute(StateV2Constants.ATTR_PACKED, StateValidation.buildPackedString(deadStamp.entries)))
        payloadAttrs.add(Attribute(StateV2Constants.ATTR_SEQ, deadStamp.seq.toString()))
        for (staleName in deadStamp.staleStates) {
            payloadAttrs.add(Attribute("${StateV2Constants.PREFIX_STALE}$staleName", "true"))
        }
    }
}

@Suppress("UNCHECKED_CAST")
private fun StateSnapshot.embracePayloadAttributes(): Pair<Attribute, Attribute> {
    (cachedPayloadStamp as? Pair<Attribute, Attribute>)?.let { return it }
    val pair = Attribute(StateV2Constants.ATTR_PACKED, packedString().orEmpty()) to
        Attribute(StateV2Constants.ATTR_SEQ, seqText().orEmpty())
    cachedPayloadStamp = pair
    return pair
}

private fun hasReservedAppStateKey(attrs: Map<String, Any>): Boolean {
    for (key in attrs.keys) {
        if (StateValidation.isReservedAppStateAttributeKey(key)) {
            return true
        }
    }
    return false
}
