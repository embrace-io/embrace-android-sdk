package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshots
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import java.util.concurrent.TimeUnit

/**
 * Works out what a log is stamped with, on the emitting thread and without taking a lock.
 *
 * @param stateSnapshots where every state's value is read from, or null where state is not journaled
 * @param stampRecords whether the app has something that receives logs, for which each record is stamped
 */
internal class LogStamper(
    private val clock: Clock,
    private val stateSnapshots: StateSnapshots?,
    private val stampRecords: Boolean,
) {

    /**
     * The stamp for [record], or null if nothing is to be added to it or left out of Embrace's copy of it, so that
     * such a log is handled as it always was.
     */
    fun stampFor(record: ReadWriteLogRecord, attributes: Map<String, Any>, context: Context): LogStamp? {
        val mark = context.get(SdkLogMark.KEY)
        val observedTimeNanos = when {
            // the SDK's own log: one reading of the clock is both its observed time and this attribute
            mark != null -> record.observedTimestamp?.takeIf { mark.givenTime }
            // the app's record: it was given a time if its time is set, and it is handled now
            (record.timestamp ?: 0) > 0 -> TimeUnit.MILLISECONDS.toNanos(clock.now())
            else -> null
        }?.toString()

        val aboutProcess = mark?.aboutProcess
        val snapshot: StateSnapshot? = when {
            stateSnapshots == null -> null
            // a log that concerns a dead process must never take the writing process's values
            aboutProcess != null -> aboutProcess.snapshot
            else -> stateSnapshots.current()
        }
        if (snapshot == null && observedTimeNanos == null && !attributes.containsKey(StateAttributes.OBSERVED_TIME)) {
            return null
        }
        return LogStamp(
            observedTimeNanos = observedTimeNanos,
            snapshot = snapshot,
            staleNames = aboutProcess?.staleNames ?: emptySet(),
            stampRecord = stampRecords,
        )
    }
}
