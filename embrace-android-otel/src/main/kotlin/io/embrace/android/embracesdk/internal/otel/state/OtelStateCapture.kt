package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.AppStateReader
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import java.util.concurrent.ConcurrentHashMap

/**
 * What the OpenTelemetry pipeline does with recorded state. It exists only when state is recorded by the recorder.
 */
class OtelStateCapture(
    val reader: AppStateReader,

    /**
     * True if the app registered a log processor or exporter, in which case its logs get a per-state attribute.
     */
    val appReceivesLogs: Boolean,

    /**
     * Whether the app's own span processors and exporters are handed every state's value on a span.
     */
    val verboseSpans: Boolean,
) {

    /**
     * The values each running span started under, by span id, kept for the verbose rendering until the span ends or is
     * discarded.
     */
    private val verboseValues = ConcurrentHashMap<String, VerboseSpanValues>()

    /**
     * Keeps the values of the span [spanId], which started under [start], and returns them. A span's values are kept once,
     * so that whoever holds them as the span starts sees its end values join them.
     */
    fun keepVerboseValues(spanId: String, start: StateSnapshot): VerboseSpanValues? =
        if (verboseSpans) verboseValues.getOrPut(spanId) { VerboseSpanValues(start) } else null

    fun verboseValues(spanId: String): VerboseSpanValues? = if (verboseSpans) verboseValues[spanId] else null

    fun releaseVerboseValues(spanId: String) {
        if (verboseSpans) {
            verboseValues.remove(spanId)
        }
    }

    internal fun keptVerboseSpanCount(): Int = verboseValues.size

    /**
     * Stamps read from dead parts' journals, by session part id, for the native crash log each dead part's crash is
     * sent as. Held only while that log is sent.
     */
    private val deadProcessStamps = ConcurrentHashMap<String, ForeignStateStamp>()

    /**
     * Runs [send], during which the native crash log of the dead part [sessionPartId] is stamped with [stamp].
     */
    fun <T> withDeadProcessStamp(sessionPartId: String, stamp: ForeignStateStamp, send: () -> T): T {
        deadProcessStamps[sessionPartId] = stamp
        try {
            return send()
        } finally {
            deadProcessStamps.remove(sessionPartId)
        }
    }

    fun deadProcessStamp(sessionPartId: String?): ForeignStateStamp? = sessionPartId?.let(deadProcessStamps::get)
}

/**
 * The values a span started under and, once it ends, those it ended under, read in the same reading as its numbers.
 */
class VerboseSpanValues(val start: StateSnapshot) {
    @Volatile
    var end: StateSnapshot? = null

    /**
     * The values an app's processor or exporter is shown: every state's value at the start, and each that differed at
     * the end.
     */
    fun attributes(): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        start.writeValues(start = true, sink = attrs::put)
        end?.let { start.writeEndValuesThatDiffer(it, attrs::put) }
        return attrs
    }
}

/**
 * Stamp for a native crash log, rebuilt from the dead part's journal: newest listed values, the journal's top sequence
 * number, and the states whose value may be stale.
 */
class ForeignStateStamp(val snapshot: StateSnapshot, val stale: List<String>)

/**
 * Keys of the context a record is emitted or a span started with.
 */
object StateContextKeys {

    /**
     * Marks a log record created only for app-registered processors and exporters; it is never added to Embrace's payload.
     */
    val STATE_EVENT: ContextKey<Boolean> = createContextKey("emb-app-state-event")

    /**
     * Carries the snapshot a span started under to an app's span processors, which see the span before the SDK knows its id.
     */
    val SPAN_START: ContextKey<StateSnapshot> = createContextKey("emb-app-state-span-start")
}

fun Context.isStateEvent(): Boolean = get(StateContextKeys.STATE_EVENT) == true

/**
 * Whether [key] is one the SDK writes on a log or span to carry state, and an app may not.
 */
fun isStateKey(key: String): Boolean = AppStateKeys.isReservedForState(key)
