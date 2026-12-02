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
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.otel.sdk.setEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.SpanTerminationMode
import io.embrace.android.embracesdk.internal.otel.state.StateContextKeys
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.tracing.createSpanContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TelemetryDestinationImpl(
    private val clock: Clock,
    private val spanService: SpanService,
    private val loggerSupplier: Provider<Logger>,
    private val currentSessionPartSpan: CurrentSessionPartSpan,
    private val stateCaptureEnabled: Boolean = false,
) : TelemetryDestination {

    override var sessionUpdateAction: (() -> Unit)? = null
    override var currentStatesProvider: () -> Map<String, Any> = { emptyMap() }

    override fun addLog(
        schemaType: SchemaType,
        severity: LogSeverity,
        message: String,
        isPrivate: Boolean,
        timestampMs: Long?,
        stateStamp: StateLogStamp?,
    ) {
        val logTimeMs = timestampMs ?: clock.now()
        val severityNumber = when (severity) {
            LogSeverity.INFO -> SeverityNumber.INFO
            LogSeverity.WARNING -> SeverityNumber.WARN
            LogSeverity.ERROR -> SeverityNumber.ERROR
        }
        val logTimeNanos = TimeUnit.MILLISECONDS.toNanos(logTimeMs)
        // observed time is this call's clock reading, even when the caller supplied the event time
        val observedTimeNanos = if (timestampMs != null) TimeUnit.MILLISECONDS.toNanos(clock.now()) else logTimeNanos
        loggerSupplier().emit(
            body = message,
            timestamp = logTimeNanos,
            observedTimestamp = observedTimeNanos,
            context = logContext(schemaType, timestampMs != null, stateStamp),
            severityNumber = severityNumber,
            severityText = getSeverityText(severityNumber),
        ) {
            if (isPrivate) {
                setStringAttribute(PrivateSpan.key, PrivateSpan.value)
            }

            with(schemaType) {
                setStringAttribute(telemetryType.key, telemetryType.value)
                attributes().forEach {
                    setStringAttribute(it.key, it.value.toPayloadString().orEmpty())
                }
            }
        }

        sessionUpdateAction?.invoke()
    }

    /**
     * Builds the emit context with the given-time flag and a replacement stamp where needed. Null lets the logger use the
     * current context.
     */
    private fun logContext(schemaType: SchemaType, givenTime: Boolean, stateStamp: StateLogStamp?): Context? {
        val stamp = when {
            !stateCaptureEnabled -> null
            schemaType is SchemaType.NativeCrash -> stateStamp ?: StateContextKeys.NO_STAMP
            schemaType is SchemaType.AeiLog -> StateContextKeys.NO_STAMP
            else -> null
        }
        if (!givenTime && stamp == null) {
            return null
        }
        var context = currentContext()
        if (givenTime) {
            context = context.set(StateContextKeys.GIVEN_TIME, true)
        }
        if (stamp != null) {
            context = context.set(StateContextKeys.LOG_STAMP, stamp)
        }
        return context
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
            timeoutMs != null -> SpanTerminationMode.Timeout(timeoutMs)
            autoTerminate -> SpanTerminationMode.OnBackground
            else -> SpanTerminationMode.None
        }

        val parent = parentSpanId?.let(spanService::getSpan)?.takeIf { parentTraceId == null || it.traceId == parentTraceId }
        val remoteParent = if (parent == null && parentTraceId != null && parentSpanId != null) {
            // Marked as sampled so the ParentBased sampler records the span whatever the remote parent's sampling decision
            createSpanContext(parentTraceId, parentSpanId) {
                isRemote = true
                isSampled = true
            }.takeIf { it.isValid }
        } else {
            null
        }

        val span = spanService.startSpan(
            name = name,
            parent = parent,
            startTimeMs = startTimeMs,
            terminationMode = mode,
            private = private,
            type = schemaType.telemetryType,
            parentSpanContext = remoteParent,
        ).apply {
            schemaType.attributes().forEach {
                addCustomAttribute(it.key, it.value)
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

    override fun addSessionPartAttribute(key: String, value: String) {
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

        override fun isValid() = span.spanContext?.isValid == true

        override fun addAttribute(key: String, value: String) {
            span.addAttribute(key, value)
        }

        override fun getStartTimeMs(): Long? = span.getStartTimeMs()

        override fun asW3cTraceparent(): String? = span.asW3cTraceParent()

        override fun setSystemAttribute(key: String, value: String) = span.setSystemAttribute(key, value)

        override fun addSystemEvent(name: String, eventTimeMs: Long, attributes: Map<String, String>) {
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
            transitionAttributes: Map<String, String>,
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
                transitionCount.incrementAndGet().toString(),
            )
            return true
        }

        override fun end(unrecordedTransitions: UnrecordedTransitions) {
            if (unrecordedTransitions.notInSession > 0) {
                spanToken.setSystemAttribute(
                    EmbStateTransitionAttributes.EMB_STATE_NOT_IN_SESSION,
                    unrecordedTransitions.notInSession.toString(),
                )
            }
            if (unrecordedTransitions.droppedByInstrumentation > 0) {
                spanToken.setSystemAttribute(
                    EmbStateTransitionAttributes.EMB_STATE_DROPPED_BY_INSTRUMENTATION,
                    unrecordedTransitions.droppedByInstrumentation.toString(),
                )
            }
            spanToken.stop()
        }
    }
}
