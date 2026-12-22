package io.embrace.android.embracesdk.internal.arch.destination

import io.embrace.android.embracesdk.internal.arch.attrs.asPair
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SessionPartStateToken
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.UnrecordedTransitions
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SendMode
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.otel.config.getMaxTotalAttributeCount
import io.embrace.android.embracesdk.internal.otel.logs.AppAttributeKeysHandoff
import io.embrace.android.embracesdk.internal.otel.sdk.setEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.setTypedAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.tracing.SpanContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TelemetryDestinationImpl(
    private val clock: Clock,
    private val spanService: SpanService,
    private val loggerSupplier: Provider<Logger>,
    private val currentSessionPartSpan: CurrentSessionPartSpan,
    private val errorHandler: ErrorHandler,
    private val appAttributeKeys: AppAttributeKeysHandoff,
    private val otelLimits: OtelLimitsConfig,
) : TelemetryDestination {

    override var sessionUpdateAction: (() -> Unit)? = null
    override var currentStatesProvider: () -> Map<String, Any> = { emptyMap() }

    override fun addLog(
        schemaType: SchemaType,
        severity: LogSeverity,
        message: String,
        isPrivate: Boolean,
        timestampMs: Long?,
    ) {
        val logTimeMs = timestampMs ?: clock.now()
        val severityNumber = when (severity) {
            LogSeverity.Info -> SeverityNumber.INFO
            LogSeverity.Warning -> SeverityNumber.WARN
            LogSeverity.Error -> SeverityNumber.ERROR
        }
        val logTimeNanos = TimeUnit.MILLISECONDS.toNanos(logTimeMs)
        val appKeys = schemaType.appAttributeKeys.let { keys ->
            if (keys.none { isSdkKey(it, schemaType, isPrivate) }) {
                keys
            } else {
                keys.filterTo(LinkedHashSet()) { !isSdkKey(it, schemaType, isPrivate) }
            }
        }
        appAttributeKeys.withKeys(appKeys) {
            loggerSupplier().emit(
                body = message,
                timestamp = logTimeNanos,
                observedTimestamp = logTimeNanos,
                severityNumber = severityNumber,
                severityText = getSeverityText(severityNumber),
            ) {
                if (isPrivate) {
                    setStringAttribute(PrivateSpan.key, PrivateSpan.value)
                }

                with(schemaType) {
                    setStringAttribute(telemetryType.key, telemetryType.value)
                    // the SDK's attributes go first, and only as many of the app's as fit OpenTelemetry's own limit beside
                    // them: past it, an OpenTelemetry implementation may drop any attribute, the SDK's included, before
                    // Embrace's limits apply
                    val entries = attributes().entries
                    // where the limit cannot be read, the app's attributes are left out rather than risk the SDK's
                    var room = errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, 0) {
                        otelLimits.getMaxTotalAttributeCount()
                    } - if (isPrivate) 2 else 1
                    errorHandler.guardSdkCodeEach(SdkErrorType.SafeDataCaptureFail, entries) {
                        if (it.key !in appKeys && !isSetByDestination(it.key, schemaType, isPrivate)) {
                            room--
                            setTypedAttribute(it.key, it.value.toAttributeValue())
                        }
                    }
                    errorHandler.guardSdkCodeEach(SdkErrorType.SafeDataCaptureFail, entries) {
                        if (it.key in appKeys && room-- > 0) {
                            setTypedAttribute(it.key, it.value.toAttributeValue())
                        }
                    }
                }
            }
        }

        sessionUpdateAction?.invoke()
    }

    override fun startSpanCapture(
        schemaType: SchemaType,
        startTimeMs: Long,
        name: String,
        parentSpanId: String?,
        parentTraceId: String?,
        autoTerminate: Boolean,
        private: Boolean,
        timeoutMs: Long?,
    ): SpanToken {
        val mode = when {
            timeoutMs != null -> AutoTerminationMode.Timeout(timeoutMs)
            autoTerminate -> AutoTerminationMode.OnBackground
            else -> AutoTerminationMode.None
        }

        val parent = parentSpanId?.let(spanService::getSpan)?.takeIf { parentTraceId == null || it.traceId == parentTraceId }
        val remoteParent = if (parent == null && parentTraceId != null && parentSpanId != null) {
            // Marked as sampled so the ParentBased sampler records the span whatever the remote parent's sampling decision
            SpanContext.create(parentTraceId, parentSpanId) {
                isRemote = true
                isSampled = true
            }.takeIf { it.isValid }
        } else {
            null
        }

        val span = spanService.startSpan(
            name = name,
            parent = parent ?: remoteParent?.toEmbraceSpanContext(),
            startTimeMs = startTimeMs,
            autoTerminationMode = mode,
            private = private,
            type = schemaType.telemetryType,
        ).apply {
            schemaType.attributes().forEach {
                addSdkAttribute(it.key, it.value)
            }
            sessionUpdateAction?.invoke()
        }
        return SpanTokenImpl(span) {
            sessionUpdateAction?.invoke()
        }
    }

    override fun startSpanCapture(
        name: String,
        startTimeMs: Long,
        parent: SpanToken?,
        type: EmbType,
        private: Boolean,
    ): SpanToken {
        val parentRef = retrieveParentReference(parent)
        val span = spanService.startSpan(
            name = name,
            startTimeMs = startTimeMs,
            parent = parentRef,
            private = private,
            type = type,
        )
        return SpanTokenImpl(span) {
            sessionUpdateAction?.invoke()
        }
    }

    override fun <T : Any> startSessionPartStateCapture(state: SchemaType.State<T>): SessionPartStateToken<T> {
        val spanToken = startSpanCapture(
            schemaType = state,
            startTimeMs = clock.now(),
        )

        return SessionPartStateTokenImpl(
            spanToken = spanToken,
        )
    }

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCodeAttribute?,
        parent: SpanToken?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        attributes: Map<String, Any>,
        events: List<SpanEvent>,
    ) {
        val parentRef = retrieveParentReference(parent)
        spanService.recordCompletedSpan(
            name = name,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
            errorCode = errorCode,
            type = type,
            parent = parentRef,
            internal = internal,
            private = private,
            attributes = attributes,
            events = events,
        )
        sessionUpdateAction?.invoke()
    }

    override fun addSessionPartEvent(schemaType: SchemaType, startTimeMs: Long): Boolean {
        val currentSession = currentSessionPartSpan.current() ?: return false
        if (!currentSessionPartSpan.canAddEvent(schemaType.telemetryType == EmbType.System.Breadcrumb)) {
            return false
        }
        return currentSession.addSystemEvent(
            schemaType.fixedObjectName.toEmbraceObjectName(),
            startTimeMs,
            schemaType.attributes() + schemaType.telemetryType.asPair(),
        ).also {
            sessionUpdateAction?.invoke()
        }
    }

    override fun addSessionPartAttribute(key: String, value: Any) {
        val currentSession = currentSessionPartSpan.current() ?: return
        currentSession.addSystemAttribute(key, value)
        sessionUpdateAction?.invoke()
    }

    override fun removeSessionPartAttribute(key: String) {
        val currentSession = currentSessionPartSpan.current() ?: return
        currentSession.removeSystemAttribute(key)
        sessionUpdateAction?.invoke()
    }

    private fun retrieveParentReference(parent: SpanToken?): EmbraceSpan? = (parent as? SpanTokenImpl)?.span

    private fun getSeverityText(severity: SeverityNumber) = when (severity) {
        SeverityNumber.WARN -> "WARNING"
        else -> severity.name
    }

    private class SpanTokenImpl(
        val span: EmbraceSdkSpan,
        private val sessionUpdateAction: () -> Unit?,
    ) : SpanToken {
        override fun stop(endTimeMs: Long?, errorCode: ErrorCodeAttribute?) {
            span.stopWithErrorCode(errorCode = errorCode, endTimeMs = endTimeMs)
            sessionUpdateAction.invoke()
        }

        override fun discard() {
            span.discard()
            sessionUpdateAction.invoke()
        }

        override fun isRecording() = span.isRecording

        override fun isValid() = span.spanContext.isValid

        override fun addAttribute(key: String, value: Any) {
            span.setAttribute(key, value)
        }

        override fun getStartTimeMs(): Long? = span.getStartTimeMs()

        override fun asW3cTraceparent(): String? = span.asW3cTraceParent()

        override fun setSystemAttribute(key: String, value: Any) = span.setSystemAttribute(key, value)

        override fun addSystemEvent(name: String, eventTimeMs: Long, attributes: Map<String, Any>) {
            span.addSystemEvent(
                name = name,
                timestampMs = eventTimeMs,
                attributes = attributes,
            )
        }
    }

    private class SessionPartStateTokenImpl<T : Any>(
        private val spanToken: SpanToken,
    ) : SessionPartStateToken<T> {
        private val transitionCount = AtomicInteger(0)

        override fun update(
            newValue: T,
            transitionTimeMs: Long,
            transitionAttributes: Map<String, Any>,
            unrecordedTransitions: UnrecordedTransitions,
        ): Boolean {
            if (!spanToken.isRecording()) {
                return false
            }
            spanToken.addSystemEvent(
                name = "transition",
                eventTimeMs = transitionTimeMs,
                attributes = transitionAttributes.toMutableMap()
                    .apply {
                        put(EmbStateTransitionAttributes.EMB_STATE_NEW_VALUE, newValue.toString())
                        val valueType = SchemaType.State.valueType(newValue)
                        if (valueType != null) {
                            put(EmbStateTransitionAttributes.EMB_STATE_VALUE_TYPE, valueType)
                        } else {
                            remove(EmbStateTransitionAttributes.EMB_STATE_VALUE_TYPE)
                        }
                        if (unrecordedTransitions.notInSession > 0) {
                            setEmbraceAttribute(EmbStateTransitionAttributes.EMB_STATE_NOT_IN_SESSION, unrecordedTransitions.notInSession)
                        }

                        if (unrecordedTransitions.droppedByInstrumentation > 0) {
                            setEmbraceAttribute(
                                EmbStateTransitionAttributes.EMB_STATE_DROPPED_BY_INSTRUMENTATION,
                                unrecordedTransitions.droppedByInstrumentation,
                            )
                        }
                    }.toMap(),
            )
            spanToken.setSystemAttribute(
                EmbStateTransitionAttributes.EMB_STATE_TRANSITION_COUNT,
                transitionCount.incrementAndGet(),
            )
            return true
        }

        override fun end(unrecordedTransitions: UnrecordedTransitions) {
            if (unrecordedTransitions.notInSession > 0) {
                spanToken.setSystemAttribute(
                    EmbStateTransitionAttributes.EMB_STATE_NOT_IN_SESSION,
                    unrecordedTransitions.notInSession,
                )
            }
            if (unrecordedTransitions.droppedByInstrumentation > 0) {
                spanToken.setSystemAttribute(
                    EmbStateTransitionAttributes.EMB_STATE_DROPPED_BY_INSTRUMENTATION,
                    unrecordedTransitions.droppedByInstrumentation,
                )
            }
            spanToken.stop()
        }
    }

    /**
     * Whether this destination sets [key] on every log itself, so its value stands over a caller's.
     */
    private fun isSetByDestination(key: String, schemaType: SchemaType, isPrivate: Boolean): Boolean =
        key == schemaType.telemetryType.key || (isPrivate && key == PrivateSpan.key)

    /**
     * Whether [key] carries the SDK's value whatever the caller passed, so it is not the app's to count under its
     * limits.
     */
    @OptIn(ExperimentalSemconv::class)
    private fun isSdkKey(key: String, schemaType: SchemaType, isPrivate: Boolean): Boolean =
        isSetByDestination(key, schemaType, isPrivate) ||
            (schemaType.telemetryType.sendMode != SendMode.Default && key == EmbSessionAttributes.EMB_PRIVATE_SEND_MODE)
}
