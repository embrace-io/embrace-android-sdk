package io.embrace.android.embracesdk.internal.logs

import android.os.Parcelable
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.config.behavior.REDACTED_LABEL
import io.embrace.android.embracesdk.internal.config.behavior.SensitiveKeysBehavior
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils.truncate
import java.io.Serializable

/**
 * Creates log records to be sent using the Open Telemetry Logs data model.
 */
class LogServiceImpl(
    private val destination: TelemetryDestination,
    private val configService: ConfigService,
    private val logLimitingService: LogLimitingService,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val otelLimits: OtelLimitsConfig,
) : LogService {

    private val cfg = configService.config.log
    private val bypassLimitsValidation = configService.isOnlyUsingOtelExporters()
    private val sensitiveKeysBehavior = SensitiveKeysBehavior(configService.config.sensitiveKeys)

    override fun log(
        message: String,
        severity: LogSeverity,
        attributes: Map<String, Any>,
        schemaProvider: (TelemetryAttributes) -> SchemaType,
    ) {
        val telemetryType = "${severity.toString().lowercase()}_log"
        if (!logLimitingService.addIfAllowed(severity)) {
            telemetryService.trackAppliedLimit(telemetryType, AppliedLimitType.Drop)
            return
        }

        destination.addLog(
            schemaType = schemaProvider(
                TelemetryAttributes(
                    customAttributes = redactSensitiveAttributes(attributes),
                ),
            ),
            severity = severity,
            message = trimToMaxLength(message, telemetryType),
        )
    }

    private fun trimToMaxLength(message: String, telemetryType: String): String {
        if (bypassLimitsValidation) {
            return message
        }
        val maxLength = if (configService.appFramework == AppFramework.Unity) {
            LOG_MESSAGE_UNITY_MAXIMUM_ALLOWED_LENGTH
        } else {
            cfg.maxMessageLength
        }

        if (message.length > maxLength) {
            telemetryService.trackAppliedLimit(telemetryType, AppliedLimitType.TruncateString)
        }
        return truncate(message, maxLength)
    }

    /**
     * Redacts sensitive values and replaces values that cannot be serialized. The count, key and value limits are
     * applied when the log is emitted, where every log passes. An attribute that cannot be handled is dropped alone.
     */
    private fun redactSensitiveAttributes(attributes: Map<String, Any>): Map<String, Any> =
        errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, emptyMap()) {
            val maxKeyLength = otelLimits.getMaxCustomAttributeKeyLength()
            val result = LinkedHashMap<String, Any>(attributes.size)
            errorHandler.guardSdkCodeEach(SdkErrorType.SafeDataCaptureFail, attributes.entries) { (key, value) ->
                // matched as the key is sent: cut to its limit, unless no limit applies
                val sentKey = if (bypassLimitsValidation) key else truncate(key, maxKeyLength)
                result[key] = if (sensitiveKeysBehavior.isSensitiveKey(sentKey)) REDACTED_LABEL else checkIfSerializable(value)
            }
            result
        }

    private fun checkIfSerializable(value: Any): Any {
        if (!(value is Parcelable || value is Serializable)) {
            return "not serializable"
        }
        return value
    }

    private companion object {

        /**
         * The default limit of Unity log messages that can be sent.
         */
        private const val LOG_MESSAGE_UNITY_MAXIMUM_ALLOWED_LENGTH = 16384
    }
}
