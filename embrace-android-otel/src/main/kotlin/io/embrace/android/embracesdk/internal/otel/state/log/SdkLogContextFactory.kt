package io.embrace.android.embracesdk.internal.otel.state.log

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.context.rootContext

/**
 * Makes the context to emit one of the SDK's own logs with. [create] allocates nothing for a log made at its own time about
 * the running process while the current context is the root context.
 */
class SdkLogContextFactory {

    // shared: most SDK logs carry this same mark, so none is allocated per log
    private val madeNowMark = LogMark(observedTimeNanos = 0, timeGiven = false)

    private val madeNowOnRoot: Context by lazy(LazyThreadSafetyMode.PUBLICATION) {
        rootContext().withLogMark(madeNowMark)
    }

    /**
     * [observedTimeNanos] is when the log is emitted and [timeGiven] whether its caller supplied the log's timestamp. With
     * [timeGiven] false the result carries a shared [LogMark], and [observedTimeNanos] is not kept.
     */
    fun create(
        observedTimeNanos: Long,
        timeGiven: Boolean,
    ): Context {
        if (timeGiven) {
            val mark = LogMark(observedTimeNanos, timeGiven)
            return currentContext().withLogMark(mark)
        }
        val current = currentContext()
        return if (current === rootContext()) madeNowOnRoot else current.withLogMark(madeNowMark)
    }
}
