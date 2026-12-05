package io.embrace.android.embracesdk.testframework.assertions

import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributes

/**
 * Remote config under which state changes are journaled, for a device every rollout selects.
 */
internal fun journaledRemoteConfig(): RemoteConfig = RemoteConfig(
    pctStateJournalEnabled = 100f,
    pctStateCaptureEnabledV2 = 100f,
    pctMultiFilePersistenceEnabled = 100f,
    backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
)

/**
 * The one span that lists a part's state changes.
 */
internal fun Envelope<SessionPartPayload>.findChangeLog(): Span = findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).single()

internal fun Span.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

internal fun SpanEvent.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

internal fun Log.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

/**
 * The events of the change log that are changes of the state called [name], in the log's order.
 */
internal fun Span.changesOf(name: String): List<SpanEvent> =
    events.orEmpty().filter { it.name == StateAttributes.CHANGE_EVENT_NAME_PREFIX + name }

internal fun SpanEvent.sequence(): Long = checkNotNull(attribute(StateAttributes.SEQUENCE)).toLong()

/**
 * Each state's value in a packed stamp, by the state's name. A generated value is told apart by [generatedIn].
 */
internal fun Log.packedValues(): Map<String, String> =
    checkNotNull(attribute(StateAttributes.PACKED)).split(';').associate { entry ->
        val separator = entry.indexOfFirst { it == '=' || it == '~' }
        entry.substring(0, separator) to entry.substring(separator + 1)
    }

/**
 * Whether the packed stamp marks the value of the state called [name] as one the SDK made up.
 */
internal fun Log.generatedIn(name: String): Boolean =
    checkNotNull(attribute(StateAttributes.PACKED)).split(';').any { it.startsWith("$name~") }
