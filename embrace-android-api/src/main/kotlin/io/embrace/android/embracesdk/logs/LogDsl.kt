package io.embrace.android.embracesdk.logs

/**
 * Sets the optional properties of a log recorded with
 * [io.embrace.android.embracesdk.internal.api.LoggingApi.logMessage].
 *
 * Call [setException] to attach a [Throwable], or [setCustomStacktrace] to attach a stacktrace without one.
 * Only the last of these calls is kept.
 */
public interface LogDsl {

    /**
     * Attaches the type, message and stacktrace of [throwable] to the log.
     */
    public fun setException(throwable: Throwable)

    /**
     * Attaches [stacktraceElements] to the log as its stacktrace.
     */
    public fun setCustomStacktrace(stacktraceElements: Array<StackTraceElement>)
}
