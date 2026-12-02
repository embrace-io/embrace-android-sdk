package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData

/**
 * Remote config under which the second version of state capture runs, given the Kotlin OpenTelemetry implementation.
 */
internal fun stateCaptureV2RemoteConfig(pctStateV2Enabled: Float = 100.0f): RemoteConfig = RemoteConfig(
    pctStateV2Enabled = pctStateV2Enabled,
    pctMultiFilePersistenceEnabled = 100.0f,
)

/**
 * A rule whose data sources register as the SDK starts, so every state has a value before the test's first action.
 */
internal fun stateCaptureTestRule(otelSdkMode: OtelSdkMode = OtelSdkMode.REGULAR): SdkIntegrationTestRule =
    SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

/**
 * The part's change log span, which is always the last span of its payload.
 */
internal fun Envelope<SessionPartPayload>.stateChangeLog(): Span {
    val last = checkNotNull(data.spans?.lastOrNull()) { "The payload has no spans" }
    check(last.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME) { "The last span is ${last.name}, not the change log" }
    return last
}

internal fun Envelope<SessionPartPayload>.hasStateChangeLog(): Boolean =
    data.spans.orEmpty().any { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME }

/**
 * The change log's events for the state named [name], in the order the payload holds them.
 */
internal fun Span.stateChanges(name: String): List<SpanEvent> =
    events.orEmpty().filter { it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + name }

internal fun Span.attribute(key: String): String? = attributes?.findAttributeValue(key)

internal fun SpanEvent.attribute(key: String): String? = attributes?.findAttributeValue(key)

internal fun Log.attribute(key: String): String? = attributes?.findAttributeValue(key)

internal fun SpanEvent.seq(): Long = checkNotNull(attribute(StateAttributeKeys.SEQ)).toLong()

internal fun SpanEvent.newValue(): String? = attribute(StateAttributeKeys.NEW_VALUE)

internal fun List<Attribute>?.keysUnder(stem: String): List<String> = orEmpty().mapNotNull(Attribute::key).filter { it.startsWith(stem) }

/**
 * Splits a packed stamp into each state's name, value and whether the SDK generated the value, undoing the escapes.
 */
internal fun unpackStamp(packed: String): List<Triple<String, String, Boolean>> {
    val entries = mutableListOf<Triple<String, String, Boolean>>()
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
                entries.add(Triple(checkNotNull(name), token.toString(), generated))
                name = null
                token.clear()
            }
            else -> token.append(char)
        }
        index++
    }
    if (name != null) {
        entries.add(Triple(name, token.toString(), generated))
    }
    return entries
}

/**
 * The value each state has in a log's packed stamp.
 */
internal fun Log.stampedValues(): Map<String, String> =
    attribute(StateAttributeKeys.PACKED)?.let(::unpackStamp)?.associate { it.first to it.second }.orEmpty()

internal fun Log.stampedSeq(): Long? = attribute(StateAttributeKeys.SEQ)?.toLong()

internal fun Span.linkedSeq(): Long? = attribute(StateAttributeKeys.SEQ)?.toLong()

internal fun Span.linkedEndSeq(): Long? = attribute(StateAttributeKeys.END_SEQ)?.toLong()

internal fun Span.droppedCount(key: String): Int? = attribute("emb.private.applied_limit.$key.drop")?.toInt()

internal fun Span.initialSeq(): Long? = attribute(StateAttributeKeys.INITIAL_SEQ)?.toLong()

internal fun Span.initialValues(): Map<String, String> = attributes.orEmpty()
    .filter { it.key?.startsWith(StateAttributeKeys.INITIAL_VALUE_PREFIX) == true }
    .associate { checkNotNull(it.key).removePrefix(StateAttributeKeys.INITIAL_VALUE_PREFIX) to it.data.orEmpty() }

/**
 * Every change the change log lists, of any state, in payload order.
 */
internal fun Span.allStateChanges(): List<SpanEvent> =
    events.orEmpty().filter { it.name?.startsWith(StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX) == true }

internal fun SpanEvent.stateName(): String = checkNotNull(name).removePrefix(StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX)

/**
 * The value of every state at [seq], worked out from the change log alone.
 */
internal fun Span.valuesAt(seq: Long): Map<String, String> {
    val values = initialValues().toMutableMap()
    allStateChanges().filter { it.seq() <= seq }.forEach { values[it.stateName()] = checkNotNull(it.newValue()) }
    return values
}

/**
 * Declares a state straight to the recorder, as a data source would, for a limit or keys none of the SDK's own states have.
 */
internal fun EventBus.declareState(name: String, limit: Int = 100, keys: List<String> = emptyList()): StateDeclaration =
    StateDeclaration(name, limit, keys).also { emit(StateDeclaration.KEY, it) }

internal fun EventBus.updateState(
    declaration: StateDeclaration,
    value: String,
    timeMs: Long,
    attributes: Map<String, String> = emptyMap(),
) {
    emit(StateUpdate.KEY, StateUpdate(declaration, value, false, timeMs, attributes, 0))
}

/**
 * The text of a log an app exporter received.
 */
@Suppress("DEPRECATION")
internal fun OtelJavaLogRecordData.bodyText(): String = body.asString()

/**
 * The sum of every state's dropped count on a change log.
 */
internal fun Span.droppedCountTotal(): Int = attributes.orEmpty()
    .filter { it.key?.startsWith(StateAttributeKeys.DROPPED_COUNT_PREFIX) == true }
    .sumOf { checkNotNull(it.data).toInt() }

/**
 * Every key under the second version's stem in a part's payload: on its spans, their events and its span snapshots.
 */
internal fun Envelope<SessionPartPayload>.secondVersionKeys(): List<String> =
    (data.spans.orEmpty() + data.spanSnapshots.orEmpty()).flatMap { span ->
        span.attributes.keysUnder(StateAttributeKeys.STEM) +
            span.events.orEmpty().flatMap { it.attributes.keysUnder(StateAttributeKeys.STEM) }
    }

@JvmName("logSecondVersionKeys")
internal fun Envelope<LogPayload>.secondVersionKeys(): List<String> =
    data.logs.orEmpty().flatMap { it.attributes.keysUnder(StateAttributeKeys.STEM) }

/**
 * The rollout codes an envelope's resource names.
 */
internal fun Envelope<*>.rolloutCodes(): List<String> =
    resource?.extras?.get("pct_rollouts")?.split(';').orEmpty()
