package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface

/**
 * Remote config that turns the second version of state capture on, with the multi-file persistence it needs.
 */
internal fun stateV2RemoteConfig(pct: Float = 100f): RemoteConfig = RemoteConfig(
    pctStateV2Enabled = pct,
    pctMultiFilePersistenceEnabled = 100f,
)

internal val stateV2Workers = listOf(
    Worker.Background.NonIoRegWorker,
    Worker.Background.IoRegWorker,
    Worker.Background.SessionPersistenceWorker,
    Worker.Background.StateReplayWorker,
)

/**
 * A setup whose workers run what they are given at once, so a test sees the journal and the replay without waiting.
 */
internal fun stateV2Setup(): EmbraceSetupInterface = EmbraceSetupInterface(workersToFake = stateV2Workers).apply {
    stateV2Workers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
}

internal fun Envelope<SessionPartPayload>.changeLog(): Span? = data.spans?.singleOrNull { it.name == StateAttributes.CHANGE_LOG_SPAN_NAME }

internal fun Envelope<SessionPartPayload>.requireChangeLog(): Span = checkNotNull(changeLog()) { "no change log in $this" }

internal fun Span.attr(key: String): String? = attributes?.lastOrNull { it.key == key }?.data

internal fun SpanEvent.attr(key: String): String? = attributes?.lastOrNull { it.key == key }?.data

internal fun Log.attr(key: String): String? = attributes?.lastOrNull { it.key == key }?.data

internal fun Span.stateEvents(): List<SpanEvent> = events.orEmpty().filter { it.name?.startsWith(StateAttributes.CHANGE_LOG_EVENT_PREFIX) == true }

internal fun SpanEvent.seq(): Long = checkNotNull(attr(StateAttributes.SEQ)).toLong()

/**
 * Every state's value at [seq], worked out from a change log's opening values and the events up to that number.
 */
internal fun Span.valuesAt(seq: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach { attr ->
        val key = attr.key ?: return@forEach
        if (key.startsWith(StateAttributes.INITIAL_VALUE_PREFIX)) {
            values[key.removePrefix(StateAttributes.INITIAL_VALUE_PREFIX)] = checkNotNull(attr.data)
        }
    }
    stateEvents().filter { it.seq() <= seq }.forEach { event ->
        values[checkNotNull(event.name).removePrefix(StateAttributes.CHANGE_LOG_EVENT_PREFIX)] =
            checkNotNull(event.attr(StateAttributes.NEW_VALUE))
    }
    return values
}

/**
 * Splits a packed stamp into each state's value, treating a generated value as plain text.
 */
internal fun unpack(packed: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    var name = StringBuilder()
    var value = StringBuilder()
    var inValue = false
    var escaped = false
    for (c in packed) {
        when {
            escaped -> {
                (if (inValue) value else name).append(c)
                escaped = false
            }
            c == '\\' -> escaped = true
            !inValue && (c == '=' || c == '~') -> inValue = true
            inValue && c == ';' -> {
                out[name.toString()] = value.toString()
                name = StringBuilder()
                value = StringBuilder()
                inValue = false
            }
            else -> (if (inValue) value else name).append(c)
        }
    }
    if (name.isNotEmpty()) {
        out[name.toString()] = value.toString()
    }
    return out
}
