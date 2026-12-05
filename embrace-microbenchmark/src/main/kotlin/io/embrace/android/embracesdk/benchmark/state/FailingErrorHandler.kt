package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorSink
import io.embrace.android.embracesdk.internal.logging.SdkErrorType

/**
 * Fails a measurement on the first error of the SDK's, so that no figure is taken from a run that went wrong.
 */
internal class FailingErrorHandler : ErrorHandler {
    override fun log(msg: String, throwable: Throwable?, severity: ErrorHandler.Severity) = Unit

    override fun trackSdkError(type: SdkErrorType, throwable: Throwable): Unit = throw IllegalStateException("$type", throwable)

    override fun drain(sink: SdkErrorSink?) = Unit

    override fun flush() = Unit

    override fun resetLimit() = Unit

    override fun close() = Unit
}
