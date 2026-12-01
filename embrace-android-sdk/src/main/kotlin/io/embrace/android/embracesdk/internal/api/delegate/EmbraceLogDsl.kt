package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.logs.LogDsl

/**
 * Setting an exception clears any custom stacktrace and vice versa, so only the last one set is kept.
 */
internal class EmbraceLogDsl : LogDsl {

    var throwable: Throwable? = null
        private set

    var stacktraceElements: Array<StackTraceElement>? = null
        private set

    override fun setException(throwable: Throwable) {
        this.throwable = throwable
        stacktraceElements = null
    }

    override fun setCustomStacktrace(stacktraceElements: Array<StackTraceElement>) {
        this.stacktraceElements = stacktraceElements
        throwable = null
    }
}
