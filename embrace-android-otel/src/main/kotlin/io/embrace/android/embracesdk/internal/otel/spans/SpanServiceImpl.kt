package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.clock.normalizeTimestampAsMillis
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.SpanDsl
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.Tracer

/**
 * Implementation of [SpanService].
 */
class SpanServiceImpl(
    private val spanRepository: SpanRepository,
    private val dataValidator: DataValidator,
    private val canStartNewSpan: (internal: Boolean, type: EmbType) -> Boolean,
    private val embraceSpanFactory: EmbraceSpanFactory,
    private val tracer: Tracer,
    private val openTelemetry: OpenTelemetry,
) : SpanService {

    override fun createSpan(
        name: String,
        parent: SpanContext?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        autoTerminationMode: AutoTerminationMode,
        startAction: (SpanStartDsl.() -> Unit)?,
    ): EmbraceSdkSpan {
        val resolvedParent = parent.resolveParent()
        return if (name.isNotBlank() && canStartSpan(resolvedParent as? EmbraceSpan, internal, type)) {
            embraceSpanFactory.create(
                OtelSpanStartArgs(
                    name = dataValidator.truncateName(name, internal),
                    type = type,
                    internal = internal,
                    private = private,
                    tracer = tracer,
                    autoTerminationMode = autoTerminationMode,
                    parentCtx = resolvedParent.toParentContext(),
                    openTelemetry = openTelemetry,
                    startAction = startAction,
                ),
            )
        } else {
            NoopEmbraceSdkSpan
        }
    }

    override fun createSpan(otelSpanStartArgs: OtelSpanStartArgs): EmbraceSdkSpan {
        return if (
            otelSpanStartArgs.initialSpanName.isNotBlank() &&
            canStartSpan(
                otelSpanStartArgs.parentContext.getEmbraceSpan(),
                otelSpanStartArgs.internal,
                otelSpanStartArgs.type,
            )
        ) {
            embraceSpanFactory.create(otelSpanStartArgs)
        } else {
            NoopEmbraceSdkSpan
        }
    }

    override fun startSpan(
        name: String,
        parent: SpanContext?,
        startTimeMs: Long?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        autoTerminationMode: AutoTerminationMode,
        startAction: (SpanStartDsl.() -> Unit)?,
    ): EmbraceSdkSpan {
        val newSpan = createSpan(
            name = name,
            parent = parent,
            type = type,
            internal = internal,
            private = private,
            autoTerminationMode = autoTerminationMode,
            startAction = startAction,
        )
        return when {
            newSpan.start(startTimeMs) -> newSpan
            else -> NoopEmbraceSdkSpan
        }
    }

    override fun <T> recordSpan(
        name: String,
        parent: SpanContext?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        autoTerminationMode: AutoTerminationMode,
        startAction: (SpanStartDsl.() -> Unit)?,
        code: (EmbraceSpan) -> T,
    ): T {
        val span = startSpan(
            name = name,
            parent = parent,
            type = type,
            internal = internal,
            private = private,
            autoTerminationMode = autoTerminationMode,
            startAction = startAction,
        )
        return try {
            code(span).also { span.end() }
        } catch (t: Throwable) {
            span.stopWithErrorCode(ErrorCodeAttribute.Failure)
            throw t
        }
    }

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        parent: SpanContext?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        attributes: Map<String, Any>,
        events: List<SpanEvent>,
        errorCode: ErrorCodeAttribute?,
        sessionIds: SessionIdsSnapshot?,
        action: (SpanDsl.() -> Unit)?,
    ): Boolean {
        if (name.isBlank()) {
            return false
        }

        // callers may supply nanosecond timestamps - normalize before validating so that the check below compares like with like
        val validStartTimeMs = startTimeMs.normalizeTimestampAsMillis()
        val validEndTimeMs = endTimeMs.normalizeTimestampAsMillis()

        if (validStartTimeMs > validEndTimeMs) {
            return false
        }

        val validName = dataValidator.truncateName(name, internal)
        val validEvents = dataValidator.truncateEvents(events, internal)
        val validAttributes = dataValidator.truncateAttributes(attributes, internal)

        val resolvedParent = parent.resolveParent()
        if (canStartSpan(resolvedParent as? EmbraceSpan, internal, type)) {
            val newSpan = embraceSpanFactory.create(
                OtelSpanStartArgs(
                    name = validName,
                    type = type,
                    internal = internal,
                    private = private,
                    tracer = tracer,
                    parentCtx = resolvedParent.toParentContext(),
                    openTelemetry = openTelemetry,
                ),
            )
            if (newSpan.start(validStartTimeMs)) {
                sessionIds?.let { ids ->
                    newSpan.setSystemAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, ids.sessionPartId)
                    newSpan.setSystemAttribute(EmbSessionAttributes.EMB_USER_SESSION_ID, ids.userSessionId)
                }
                validAttributes.forEach {
                    newSpan.setAttribute(it.key, it.value)
                }
                validEvents.forEach {
                    newSpan.addEvent(it.name, it.timestampNanos.nanosToMillis(), it.attributes)
                }
                action?.invoke(newSpan)
                return newSpan.stopWithErrorCode(errorCode, endTimeMs)
            }
        }

        return false
    }

    override fun getSpan(spanId: String): EmbraceSpan? = spanRepository.getEmbraceSpan(spanId = spanId)

    /**
     * Resolves the parent a caller supplied:
     * - an [EmbraceSpan], or the [SpanContext] of a span this SDK tracks, resolves to that span, so the new span gets it as its
     *   [EmbraceSpan.parent] and [canStartSpan] applies the rule that the parent must have started.
     * - a valid [SpanContext] of a span this SDK doesn't track, such as a remote one, is used as is.
     * - an invalid [SpanContext] resolves to null, so the new span is a root.
     */
    private fun SpanContext?.resolveParent(): SpanContext? = when {
        this == null || this is EmbraceSpan -> this
        else -> spanRepository.getEmbraceSpan(spanId)?.takeIf { it.traceId == traceId } ?: takeIf { it.isValid }
    }

    /**
     * An Embrace parent must have started. That is checked first because [canStartNewSpan] counts the span towards the session part
     * limits once it returns true.
     */
    private fun canStartSpan(parent: EmbraceSpan?, internal: Boolean, type: EmbType): Boolean =
        (parent == null || parent.spanContext.isValid) && canStartNewSpan(internal, type)

    private fun SpanContext?.toParentContext(): Context? = when (this) {
        null -> null
        is EmbraceSdkSpan -> createContext()
        else -> Span.storeInContext(Context.root(), Span.nonRecording(toOtelSpanContext()))
    }
}
