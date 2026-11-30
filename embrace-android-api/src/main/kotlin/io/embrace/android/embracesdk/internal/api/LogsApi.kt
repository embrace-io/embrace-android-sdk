package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * The public API that is used to send log messages.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface LogsApi {

    /**
     * Remotely logs a message at the given severity level. These log messages will appear as part of the session
     * timeline, and can be used to describe what was happening at a particular time within the app.
     *
     * @param message    the message to remotely log
     * @param severity   the severity level of the log message
     * @param properties the properties to attach to the log message
     */
    public fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any> = emptyMap(),
    )

    /**
     * Remotely logs a message at the given severity level with an attachment. These log messages will appear
     * as part of the session timeline, and can be used to describe what was happening at a particular
     * time within the app.
     *
     * @param message    the message to remotely log
     * @param severity   the severity level of the log message
     * @param properties the properties to attach to the log message
     * @param attachment an attachment to include with the log message. This must be < 1MB in size.
     */
    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    public fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any> = emptyMap(),
        attachment: ByteArray,
    )

    /**
     * Remotely logs a message at the given severity level with an attachment that has been persisted on a 3rd party
     * hosting solution. These log messages will appear as part of the session timeline, and can be used to
     * describe what was happening at a particular time within the app.
     *
     * @param message    the message to remotely log
     * @param severity   the severity level of the log message
     * @param properties the properties to attach to the log message
     * @param attachmentId a UUID that identifies the attachment
     * @param attachmentUrl a URL that gives the location of the attachment
     */
    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    public fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any> = emptyMap(),
        attachmentId: String,
        attachmentUrl: String,
    )

    /**
     * Remotely logs a message at INFO level. These log messages will appear as part of the session
     * timeline, and can be used to describe what was happening at a particular time within the app.
     *
     * @param message the message to remotely log
     */
    public fun logInfo(message: String)

    /**
     * Remotely logs a message at WARN level. These log messages will appear as part of the session
     * timeline, and can be used to describe what was happening at a particular time within the app.
     *
     * @param message the message to remotely log
     */
    public fun logWarning(message: String)

    /**
     * Remotely logs a message at ERROR level. These log messages will appear as part of the session
     * timeline, and can be used to describe what was happening at a particular time within the app.
     *
     * @param message the message to remotely log
     */
    public fun logError(message: String)

    /**
     * Remotely logs a Throwable/Exception at given severity level. These log messages and stacktraces
     * will appear as part of the session timeline, and can be used to describe what was happening
     * at a particular time within the app.
     *
     * @param throwable       the throwable to remotely log
     * @param severity        the severity level of the log message
     * @param properties      custom key-value pairs to include with the log message
     * @param message         the message to remotely log instead of the throwable message
     */
    public fun logException(
        throwable: Throwable,
        severity: Severity = Severity.Error,
        properties: Map<String, Any> = emptyMap(),
        message: String? = null,
    )

    /**
     * Remotely logs a custom stacktrace at given severity level. These log messages and stacktraces
     * will appear as part of the session timeline, and can be used to describe what was happening
     * at a particular time within the app.
     *
     * @param stacktraceElements the stacktrace to remotely log
     * @param severity           the severity level of the log message
     * @param properties         custom key-value pairs to include with the log message
     * @param message            the message to remotely log instead of the throwable message
     */
    public fun logCustomStacktrace(
        stacktraceElements: Array<StackTraceElement>,
        severity: Severity = Severity.Error,
        properties: Map<String, Any> = emptyMap(),
        message: String? = null,
    )
}
