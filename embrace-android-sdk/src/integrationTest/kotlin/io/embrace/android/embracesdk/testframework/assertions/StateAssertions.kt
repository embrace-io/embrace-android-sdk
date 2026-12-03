package io.embrace.android.embracesdk.testframework.assertions

import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent

private const val CHANGE_LOG_NAME = "emb-states"
private const val EVENT_PREFIX = "emb-state-"
private const val INITIAL_VALUE_PREFIX = "emb.app.state.initial_value."
private const val SEQUENCE = "emb.app.state.seq"
private const val NEW_VALUE = "emb.app.state.new_value"
private const val PACKED = "emb.app.state.packed"

/**
 * The remote configuration of a device on which states are recorded through the state recorder: its own switch, and
 * the persistence it needs. The OpenTelemetry implementation it also needs is the test rule's to choose.
 */
internal fun stateRecorderRemoteConfig(backgroundActivity: Boolean = false): RemoteConfig = RemoteConfig(
    pctStateV2Enabled = 100.0f,
    pctMultiFilePersistenceEnabled = 100.0f,
    backgroundActivityConfig = BackgroundActivityRemoteConfig(if (backgroundActivity) 100.0f else 0.0f),
)

/**
 * The one span that lists a session part's state changes.
 */
internal fun Envelope<SessionPartPayload>.findChangeLog(): Span = findSpansByName(CHANGE_LOG_NAME).single()

internal fun Envelope<SessionPartPayload>.findChangeLogOrNull(): Span? = findSpansByName(CHANGE_LOG_NAME).singleOrNull()

internal fun Span.attribute(key: String): String? = attributes?.findAttributeValue(key)

internal fun SpanEvent.attribute(key: String): String? = attributes?.findAttributeValue(key)

internal fun Log.attribute(key: String): String? = attributes?.findAttributeValue(key)

/**
 * The values of the changes of the state called [name] that this change log lists, in its order.
 */
internal fun Span.listedValuesOf(name: String): List<String?> =
    events.orEmpty().filter { it.name == EVENT_PREFIX + name }.map { it.attribute(NEW_VALUE) }

/**
 * The numbers of every change this change log lists, in its order.
 */
internal fun Span.listedSequences(): List<Long> = events.orEmpty().map { checkNotNull(it.attribute(SEQUENCE)).toLong() }

/**
 * Each state's value at [sequence] as this change log alone gives it: the values the part opened with, then every
 * change it lists up to that number.
 */
internal fun Span.valuesAt(sequence: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach { attribute ->
        val key = attribute.key.orEmpty()
        if (key.startsWith(INITIAL_VALUE_PREFIX)) {
            values[key.removePrefix(INITIAL_VALUE_PREFIX)] = attribute.data.orEmpty()
        }
    }
    events.orEmpty().forEach { event ->
        if (checkNotNull(event.attribute(SEQUENCE)).toLong() <= sequence) {
            values[checkNotNull(event.name).removePrefix(EVENT_PREFIX)] = checkNotNull(event.attribute(NEW_VALUE))
        }
    }
    return values
}

/**
 * Each state's value as the packed stamp on this log gives it, with the text put back as it was before it was packed.
 */
internal fun Log.packedValues(): Map<String, String> = unpack(checkNotNull(attribute(PACKED))).mapValues { it.value.first }

/**
 * The states whose value in the packed stamp on this log is marked as one the SDK made up.
 */
internal fun Log.packedGeneratedNames(): Set<String> = unpack(checkNotNull(attribute(PACKED))).filterValues { it.second }.keys

private fun unpack(packed: String): Map<String, Pair<String, Boolean>> {
    val values = LinkedHashMap<String, Pair<String, Boolean>>()
    val name = StringBuilder()
    val value = StringBuilder()
    var inValue = false
    var generated = false
    var index = 0
    while (index <= packed.length) {
        val char = packed.getOrNull(index)
        when {
            char == null || char == ';' -> {
                if (name.isNotEmpty()) {
                    values[name.toString()] = value.toString() to generated
                }
                name.setLength(0)
                value.setLength(0)
                inValue = false
                generated = false
            }
            char == '\\' -> {
                index++
                (if (inValue) value else name).append(packed[index])
            }
            !inValue && (char == '=' || char == '~') -> {
                inValue = true
                generated = char == '~'
            }
            else -> (if (inValue) value else name).append(char)
        }
        index++
    }
    return values
}
