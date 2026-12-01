package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import java.util.concurrent.ConcurrentHashMap

/**
 * How state reaches spans and logs in the OpenTelemetry pipeline when the second version of state capture runs.
 *
 * @param verbose whether an app's exporters and processors see every state's value on a span
 * @param logReceivers whether the app added a log processor or a log exporter
 * @param spanReceivers whether the app added a span processor or a span exporter
 */
class StateOtel(
    val recorder: StateRecorder,
    val verbose: Boolean,
    val logReceivers: Boolean,
    val spanReceivers: Boolean,
) {
    /** The values running spans started under, held only in the verbose rendering, keyed by span id. */
    val holds: ConcurrentHashMap<String, SpanStateHold>? = if (verbose && spanReceivers) ConcurrentHashMap() else null

    /** Whether a log record gets the per-state attributes for an app's own processors and exporters. */
    val plainOnLogs: Boolean get() = logReceivers

    /**
     * The span link at a span's start time: a hold with the snapshot that held then, or null when that time is older than the
     * window, which leaves the span unlinked.
     */
    fun linkAt(startTimeMs: Long): SpanStateHold? = recorder.window.at(startTimeMs)?.let(::SpanStateHold)

    fun snapshotAt(timeMs: Long): StateSnapshot? = recorder.window.at(timeMs)

    companion object {
        /** Marks a log record as one of the replayed state events, which reach only an app's own processors and exporters. */
        val REPLAY_KEY: ContextKey<Boolean> = createContextKey("emb-state-replay")

        /** Carries the time an SDK log was handled, in nanoseconds, when its caller gave it a time of its own. */
        val GIVEN_TIME_KEY: ContextKey<Long> = createContextKey("emb-log-given-time")

        /** Carries the values a log about a process that died is stamped with. */
        val DEAD_STAMP_KEY: ContextKey<DeadProcessStamp> = createContextKey("emb-dead-process-stamp")

        fun isStateKey(key: String): Boolean = StateAttributes.isUnderStem(key)
    }
}

/**
 * What a linked span knows of state: the snapshot at its start, and once it ends, the one at its end.
 */
class SpanStateHold(val start: StateSnapshot) {
    @Volatile
    var end: StateSnapshot? = null

    /** The start number as written on the span, or null when no state had a value yet. */
    val startSeq: Long? get() = start.seq.takeIf { it > 0 }

    /**
     * The verbose values for an app's exporters and processors: the start values, and after the end, each value that
     * differed at the end.
     */
    fun verboseValues(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val s = start
        for (i in 0 until s.size) {
            val slot = s.slot(i)
            val value = s.value(i)
            out[slot.valueKey] = value.text
            if (value.generated) {
                out[slot.valueTypeKey] = StateAttributes.SYSTEM
            }
        }
        val e = end ?: return out
        for (i in 0 until e.size) {
            val slot = e.slot(i)
            val value = e.value(i)
            if (s.valueOf(slot.name) != value) {
                out[slot.endValueKey] = value.text
                if (value.generated) {
                    out[slot.endValueTypeKey] = StateAttributes.SYSTEM
                }
            }
        }
        return out
    }
}
