package io.embrace.android.embracesdk.internal.otel.state.log

import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * What the SDK says about a log record it emits itself, passed to its log processor in the context the record is emitted
 * with. A record carrying none was made by the app.
 *
 * @param observedTimeNanos when the SDK emitted the log. Only meaningful when [timeGiven] is true: the mark shared by logs
 * that were given no time holds 0 here
 * @param timeGiven whether the caller supplied the log's timestamp
 */
class LogMark(
    val observedTimeNanos: Long,
    val timeGiven: Boolean,
) {

    companion object {
        internal val key: ContextKey<LogMark> = createContextKey("embrace-log-mark")
    }
}
