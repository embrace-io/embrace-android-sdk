package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.DeadProcessState
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.context.rootContext

/**
 * What the SDK says about a log record it emits itself, passed to its log processor in the context the record is emitted
 * with. A record carrying none was made by the app.
 *
 * @param observedTimeNanos when the SDK emitted the log. Only meaningful when [timeGiven] is true: the mark shared by logs
 * that were given no time holds 0 here
 * @param timeGiven whether the caller supplied the log's timestamp
 * @param deadProcessState for a log about a process that has died, the state that process had, if known
 * @param appReceiversOnly whether the record is meant for the app's own log receivers alone
 */
class LogMark(
    val observedTimeNanos: Long,
    val timeGiven: Boolean,
    val deadProcessState: DeadProcessState? = null,
    val appReceiversOnly: Boolean = false,
)

private val logMarkKey: ContextKey<LogMark> = createContextKey("embrace-log-mark")

/**
 * The mark of a log the SDK makes at the log's own time about the running process. Every such log is marked alike, so they
 * share this one.
 */
private val madeNowMark = LogMark(observedTimeNanos = 0, timeGiven = false)

/**
 * The root context with [madeNowMark] on it, kept because most logs are emitted with nothing else in the context.
 */
private val madeNowOnRoot: Context by lazy(LazyThreadSafetyMode.PUBLICATION) {
    rootContext().set(logMarkKey, madeNowMark)
}

/**
 * The mark the record emitted with this context carries, or null if it has none.
 */
fun Context.logMark(): LogMark? = get(logMarkKey)

/**
 * The current context with [mark] added, for emitting one of the SDK's own log records.
 */
fun contextWith(mark: LogMark): Context = currentContext().set(logMarkKey, mark)

/**
 * The context to emit one of the SDK's own logs with. [observedTimeNanos] is when the log is emitted, [timeGiven] whether
 * its caller supplied the log's timestamp, and [deadProcessState] the state of the earlier process the log reports on.
 *
 * With [timeGiven] false and no [deadProcessState] the result carries a shared [LogMark], and [observedTimeNanos] is not
 * kept. That case allocates nothing when the current context is the root context.
 */
fun contextForSdkLog(observedTimeNanos: Long, timeGiven: Boolean, deadProcessState: DeadProcessState?): Context {
    if (timeGiven || deadProcessState != null) {
        return contextWith(LogMark(observedTimeNanos, timeGiven, deadProcessState))
    }
    val current = currentContext()
    return if (current === rootContext()) madeNowOnRoot else current.set(logMarkKey, madeNowMark)
}
