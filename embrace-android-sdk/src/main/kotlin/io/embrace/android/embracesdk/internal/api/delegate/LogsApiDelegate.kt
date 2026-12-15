package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.api.LoggingApi
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Exception
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log
import io.embrace.android.embracesdk.internal.arch.schema.SendMode
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logs.LogExceptionType
import io.embrace.android.embracesdk.internal.logs.LogService
import io.embrace.android.embracesdk.internal.logs.attachments.Attachment
import io.embrace.android.embracesdk.internal.logs.attachments.Attachment.EmbraceHosted
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentErrorCode
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.serialization.truncatedStacktrace
import io.embrace.android.embracesdk.internal.session.orchestrator.PayloadStore
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.getSafeStackTrace
import io.embrace.android.embracesdk.logs.LogDsl
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes

internal class LogsApiDelegate(
    private val logService: Lazy<LogService>,
    private val attachmentService: AttachmentService,
    private val errorHandler: ErrorHandler,
    private val payloadStore: PayloadStore?,
    private val serializer: PlatformSerializer,
    private val telemetryService: InternalTelemetryService,
) : LoggingApi {

    override fun logMessage(
        message: String,
        severity: Severity,
        attributes: Map<String, Any>,
        action: (LogDsl.() -> Unit)?,
    ) {
        logMessageImpl(
            severity = severity,
            message = message,
            attributes = attributes,
            exceptionData = action?.let { EmbraceLogDsl().apply(it).toExceptionData(message) },
        )
    }

    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    override fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any>,
        attachment: ByteArray,
    ) {
        val obj = attachmentService.createAttachment(attachment)
        logAttachmentErrorIfNeeded(obj)
        logMessageImpl(
            severity = severity,
            message = message,
            attributes = properties,
            attachment = obj,
        )
    }

    @Deprecated("Log attachments are deprecated and will be removed in a future release.")
    override fun logMessage(
        message: String,
        severity: Severity,
        properties: Map<String, Any>,
        attachmentId: String,
        attachmentUrl: String,
    ) {
        val obj = attachmentService.createAttachment(attachmentId, attachmentUrl)
        logAttachmentErrorIfNeeded(obj)
        logMessageImpl(
            severity = severity,
            message = message,
            attributes = properties,
            attachment = obj,
        )
    }

    private fun logAttachmentErrorIfNeeded(obj: Attachment) {
        val msg = when (obj.errorCode) {
            AttachmentErrorCode.AttachmentTooLarge -> "Supplied attachment exceeds 1Mb limit. This attachment will not be uploaded."
            AttachmentErrorCode.OverMaxAttachments ->
                "A maximum of 5 attachments are allowed per session. This attachment will not be uploaded."
            AttachmentErrorCode.Unknown -> "An unknown error occurred while processing the attachment."
            else -> return
        }
        telemetryService.trackAppliedLimit("attachment", AppliedLimitType.Drop)
        errorHandler.log(msg, RuntimeException(msg), severity = ErrorHandler.Severity.Error)
    }

    private fun EmbraceLogDsl.toExceptionData(message: String): ExceptionData? {
        throwable?.let { exc ->
            // app-defined Throwables can override getMessage() and getStackTrace() with code that throws:
            // leave out what cannot be read and keep the rest
            return ExceptionData(
                name = exc.javaClass.simpleName,
                message = runCatching { exc.message.orEmpty() }.getOrNull(),
                stacktrace = exc.getSafeStackTrace()?.let(::serializeStacktrace),
                logExceptionType = LogExceptionType.Handled,
            )
        }
        stacktraceElements?.let {
            return ExceptionData(
                name = null,
                // logMessage, and logCustomStacktrace through it, pass "" for no message, which is not an exception message
                message = message.ifEmpty { null },
                stacktrace = serializeStacktrace(it),
                logExceptionType = LogExceptionType.Handled,
            )
        }
        return null
    }

    fun logMessageImpl(
        severity: Severity,
        message: String,
        attributes: Map<String, Any> = emptyMap(),
        exceptionData: ExceptionData? = null,
        attachment: Attachment? = null,
    ) {
        errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) {
            val dst = logService.value
            sendLog(attributes, exceptionData, attachment, severity, dst, message)
        }
    }

    private fun sendLog(
        attributes: Map<String, Any>,
        exceptionData: ExceptionData?,
        attachment: Attachment?,
        severity: Severity,
        dst: LogService,
        message: String,
    ) {
        // one read of the caller's map, so the schema choice and the attributes cannot see different states of it
        val callerAttrs = attributes.toMutableMap()
        // also removes from callerAttrs each key the SDK sets, so it must run before the log is sent
        val schemaProvider = createSchemaProvider(callerAttrs, exceptionData, attachment)

        // map severity value
        val logSeverity = when (severity) {
            Severity.Info -> LogSeverity.Info
            Severity.Warning -> LogSeverity.Warning
            Severity.Error -> LogSeverity.Error
        }

        // send log
        dst.log(
            message = message,
            severity = logSeverity,
            attributes = callerAttrs,
            schemaProvider = schemaProvider,
        )

        // store attachment
        if (attachment is EmbraceHosted && attachment.shouldAttemptUpload()) {
            val envelope = Envelope(data = Pair(attachment.id, attachment.bytes))
            payloadStore?.storeAttachment(envelope)
        }
    }

    /**
     * Gets a provider for the SchemaType that should be used for the log. Ordinarily this will be [SchemaType.Log] but
     * it's also possible for [SchemaType.Exception] or [SchemaType.Custom] to be supplied.
     *
     * This is the one place the logging API builds its own attributes. It picks the schema type from the caller's
     * `emb.type`, else from the exception's handling marker, else from a caller's `emb.exception_handling`, and the
     * send mode from the caller's attributes; and it populates the exception's and attachment's attributes, which
     * [forEachSdkAttribute] lists. The provider sets those on the schema tier of the [TelemetryAttributes] it is
     * given, so the caller's attribute limits never count, truncate or redact them, and they win over a caller's
     * attribute with the same key. Each of those keys is removed from [callerAttrs], so a caller's value it replaces
     * takes no slot under those limits.
     */
    private fun createSchemaProvider(
        callerAttrs: MutableMap<String, Any>,
        exceptionData: ExceptionData?,
        attachment: Attachment?,
    ): (TelemetryAttributes) -> SchemaType {
        forEachSdkAttribute(exceptionData, attachment) { key, _ -> callerAttrs.remove(key) }

        val type = callerAttrs["emb.type"] as? String
        val sendMode = callerAttrs[EmbSessionAttributes.EMB_PRIVATE_SEND_MODE] as? String
        // hosted SDKs pass the handling marker as an attribute of their own
        val handledMode = exceptionData?.logExceptionType?.takeIf { it != LogExceptionType.None }?.value
            ?: callerAttrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING] as? String

        val schemaProvider: (TelemetryAttributes) -> SchemaType = when {
            type != null -> createCustomSchema(type, sendMode) ?: ::Log
            handledMode == LogExceptionType.Unhandled.value -> ::Exception
            handledMode == LogExceptionType.Handled.value -> ::Exception
            else -> ::Log
        }
        if (exceptionData == null && attachment == null) {
            return schemaProvider
        }
        return { telemetryAttributes ->
            forEachSdkAttribute(exceptionData, attachment) { key, value ->
                telemetryAttributes.setAttribute(key, value, keepBlankishValues = true)
            }
            schemaProvider(telemetryAttributes)
        }
    }

    /**
     * The SDK's own attributes for a log: the exception's, its handling marker, and the attachment's. One list serves
     * both removing their keys from the caller's copy and setting them in the provider, so the two cannot disagree,
     * and it is read in place so that a log does not allocate a map for them.
     */
    private inline fun forEachSdkAttribute(
        exceptionData: ExceptionData?,
        attachment: Attachment?,
        action: (key: String, value: String) -> Unit,
    ) {
        exceptionData?.name?.let { action(ExceptionAttributes.EXCEPTION_TYPE, it) }
        exceptionData?.message?.let { action(ExceptionAttributes.EXCEPTION_MESSAGE, it) }
        exceptionData?.stacktrace?.let { action(ExceptionAttributes.EXCEPTION_STACKTRACE, it) }
        exceptionData?.logExceptionType?.takeIf { it != LogExceptionType.None }?.let {
            action(EmbAndroidAttributes.EMB_EXCEPTION_HANDLING, it.value)
        }
        attachment?.attributes?.forEach { (key, value) -> action(key, value) }
    }

    private fun createCustomSchema(type: String, sendMode: String?): ((TelemetryAttributes) -> SchemaType)? {
        val mode = SendMode.fromString(sendMode)
        val parts = type.split(".")
        if (parts.size != 2) {
            return null
        }
        return { SchemaType.Custom(parts[0], parts[1], it, mode) }
    }

    private fun serializeStacktrace(elements: Array<StackTraceElement>): String? =
        errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, null) {
            serializer.truncatedStacktrace(elements)
        }
}
