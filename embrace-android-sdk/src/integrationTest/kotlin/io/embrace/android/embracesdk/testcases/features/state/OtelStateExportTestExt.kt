package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry

/**
 * Remote config that turns on state capture v2 and the multi-file persistence it needs. The test rule's Kotlin mode supplies the
 * Kotlin OpenTelemetry implementation.
 */
internal fun v2OnRemoteConfig(): RemoteConfig = RemoteConfig(
    pctStateV2Enabled = 100.0f,
    pctMultiFilePersistenceEnabled = 100.0f,
)

/**
 * The same conditions with only v2's own switch off.
 */
internal fun v2OffRemoteConfig(): RemoteConfig = RemoteConfig(
    pctStateV2Enabled = 0.0f,
    pctMultiFilePersistenceEnabled = 100.0f,
)

internal fun List<Attribute>?.payloadAttribute(key: String): String? = this?.findAttributeValue(key)

/**
 * The keys under the SDK's state stem, in the order given.
 */
internal fun Iterable<String>.stateStemKeys(): List<String> = filter(StateAttributeKeys::isReserved)

/**
 * The number the change log gave to the change of [state] to [value].
 */
internal fun Envelope<SessionPartPayload>.seqOfChange(state: String, value: String): Long {
    val events = findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME).events.orEmpty()
    val event = checkNotNull(
        events.singleOrNull {
            it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + state &&
                it.attributes.payloadAttribute(StateAttributeKeys.NEW_VALUE) == value
        }
    ) { "No one change of $state to $value in ${events.map { it.name to it.attributes }}" }
    return checkNotNull(event.attributes.payloadAttribute(StateAttributeKeys.SEQ)).toLong()
}

/**
 * Every change event the change log lists, in its order.
 */
internal fun Envelope<SessionPartPayload>.listedChanges(): List<SpanEvent> =
    findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME).events.orEmpty()
        .filter { it.name?.startsWith(StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX) == true }

internal fun Span.stateStemAttributeKeys(): List<String> = attributes.orEmpty().mapNotNull(Attribute::key).stateStemKeys()

/**
 * Reads a packed stamp back into its entries, undoing the escapes.
 */
internal fun decodePackedStamp(packed: String): List<StateEntry> {
    val entries = mutableListOf<StateEntry>()
    val token = StringBuilder()
    var name: String? = null
    var generated = false
    var index = 0
    while (index < packed.length) {
        val char = packed[index]
        when {
            char == '\\' -> {
                index++
                token.append(packed[index])
            }
            name == null && (char == '=' || char == '~') -> {
                name = token.toString()
                generated = char == '~'
                token.clear()
            }
            char == ';' -> {
                entries.add(StateEntry(checkNotNull(name), token.toString(), generated))
                name = null
                token.clear()
            }
            else -> token.append(char)
        }
        index++
    }
    name?.let { entries.add(StateEntry(it, token.toString(), generated)) }
    return entries
}

/**
 * The plain attributes an app's record carries for [entries], in the order the SDK writes them.
 */
internal fun expectedPlainStamp(entries: List<StateEntry>): List<Pair<String, String>> = entries.flatMap { entry ->
    listOfNotNull(
        (StateAttributeKeys.VALUE_TYPE_PREFIX + entry.name to StateAttributeKeys.SYSTEM_VALUE_TYPE).takeIf { entry.generated },
        StateAttributeKeys.VALUE_PREFIX + entry.name to entry.value,
    )
}
