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
 * @param logReceivers whether the app registered anything that receives log records
 * @param spanReceivers whether the app registered anything that receives spans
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

    fun snapshotAt(timeMs: Long): StateSnapshot? = recorder.window.at(timeMs)

    companion object {
        /** Tags a replayed state event: delivered to the app's log pipeline, never stored for Embrace. */
        val REPLAY_KEY: ContextKey<Boolean> = createContextKey("emb-state-replay")

        /** Carries the time an SDK log was handled, in nanoseconds, when its caller gave it a time of its own. */
        val GIVEN_TIME_KEY: ContextKey<Long> = createContextKey("emb-log-given-time")

        /** Carries a finished process's recorded state onto the log that reports it. */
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
