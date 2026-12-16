package io.embrace.android.embracesdk.api

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.logs.LogDsl

/**
 * The public API that is used to send log messages.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface LoggingApi {

    /**
     * Remotely logs a message at the given severity level. These log messages will appear as part of the session
     * timeline, and can be used to describe what was happening at a particular time within the app.
     *
     * @param message    the message to remotely log
     * @param severity   the severity level of the log message
     * @param attributes the attributes to attach to the log message
     * @param action     sets the log's optional properties, such as an exception or custom stacktrace
     */
    public fun logMessage(
        message: String,
        severity: Severity = Severity.Info,
        attributes: Map<String, Any> = emptyMap(),
        action: (LogDsl.() -> Unit)? = null,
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
     * Remotely logs a message at INFO level.
     */
    @Deprecated("Use logMessage(message) instead.", ReplaceWith("logMessage(message)"))
    public fun logInfo(message: String) {
        logMessage(message, Severity.Info)
    }

    /**
     * Remotely logs a message at WARN level.
     */
    @Deprecated(
        "Use logMessage(message, Severity.Warning) instead.",
        ReplaceWith("logMessage(message, Severity.Warning)", "io.embrace.android.embracesdk.Severity"),
    )
    public fun logWarning(message: String) {
        logMessage(message, Severity.Warning)
    }

    /**
     * Remotely logs a message at ERROR level.
     */
    @Deprecated(
        "Use logMessage(message, Severity.Error) instead.",
        ReplaceWith("logMessage(message, Severity.Error)", "io.embrace.android.embracesdk.Severity"),
    )
    public fun logError(message: String) {
        logMessage(message, Severity.Error)
    }

    /**
     * Remotely logs a Throwable/Exception at given severity level.
     */
    @Deprecated(
        "Use logMessage(message, severity, properties) { setException(throwable) } instead.",
        ReplaceWith("logMessage(message ?: throwable.message.orEmpty(), severity, properties) { setException(throwable) }"),
    )
    public fun logException(
        throwable: Throwable,
        severity: Severity = Severity.Error,
        properties: Map<String, Any> = emptyMap(),
        message: String? = null,
    ) {
        // an app-defined Throwable can override getMessage() with code that throws
        val resolvedMessage = message ?: runCatching { throwable.message }.getOrNull().orEmpty()
        logMessage(resolvedMessage, severity, properties) {
            setException(throwable)
        }
    }

    /**
     * Remotely logs a custom stacktrace at given severity level.
     */
    @Deprecated(
        "Use logMessage(message, severity, properties) { setCustomStacktrace(stacktraceElements) } instead.",
        ReplaceWith(
            "logMessage(message.orEmpty(), severity, properties) { setCustomStacktrace(stacktraceElements) }",
        ),
    )
    public fun logCustomStacktrace(
        stacktraceElements: Array<StackTraceElement>,
        severity: Severity = Severity.Error,
        properties: Map<String, Any> = emptyMap(),
        message: String? = null,
    ) {
        logMessage(message.orEmpty(), severity, properties) {
            setCustomStacktrace(stacktraceElements)
        }
    }
}
