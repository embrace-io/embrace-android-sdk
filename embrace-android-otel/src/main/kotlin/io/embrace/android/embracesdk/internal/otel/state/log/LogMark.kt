package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.state.DeadProcessState
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * What the SDK says about a log record it emits itself, passed to its log processor in the context the record is emitted
 * with. A record carrying none was made by the app.
 *
 * @param observedTimeNanos when the SDK emitted the log. Only meaningful when [timeGiven] is true: the mark shared by logs
 * that were given no time holds 0 here
 * @param timeGiven whether the caller supplied the log's timestamp
 * @param deadProcessState for a log about a process that has died, the state that process had, if known
 * @param appReceiversOnly whether the record is meant for the app's own log receivers alone
 * @param aboutEarlierProcess set by the SDK's log call for a log that reports on a process other than the one emitting it.
 * When true the processor takes state from [deadProcessState] only and never from the recorder. No attribute of the record
 * is read to decide this
 */
class LogMark(
    val observedTimeNanos: Long,
    val timeGiven: Boolean,
    val deadProcessState: DeadProcessState? = null,
    val appReceiversOnly: Boolean = false,
    val aboutEarlierProcess: Boolean = deadProcessState != null,
) {

    companion object {
        internal val key: ContextKey<LogMark> = createContextKey("embrace-log-mark")
    }
}
