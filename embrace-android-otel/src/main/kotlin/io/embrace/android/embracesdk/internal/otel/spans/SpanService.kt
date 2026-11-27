package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.SpanStartAction
import io.opentelemetry.kotlin.tracing.SpanContext

/**
 * Internal service that supports the creation and recording of [EmbraceSpan]
 */
interface SpanService {

    /**
     * Return an [EmbraceSpan] instance that can be used to record spans. Returns noop instance if at least one input parameter
     * is not valid or if the SDK or session is not in a state where a new span can be recorded. [parentSpanContext] is used as
     * the parent when [parent] is null.
     */
    fun createSpan(
        name: String,
        parent: EmbraceSpan? = null,
        parentSpanContext: SpanContext? = null,
        type: EmbType = EmbType.Performance.Default,
        internal: Boolean = true,
        private: Boolean = false,
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        startAction: (SpanStartAction.() -> Unit)? = null,
    ): EmbraceSdkSpan

    /**
     * Return an [EmbraceSpan] instance that can be used to record spans given the [OtelSpanStartArgs]. Returns noop instance if the builder
     * will not build a valid span or if the SDK and session is not in a state where a new span can be recorded.
     */
    fun createSpan(otelSpanStartArgs: OtelSpanStartArgs): EmbraceSdkSpan

    /**
     * Create, start, and return a new [EmbraceSpan] with the given parameters
     */
    fun startSpan(
        name: String,
        parent: EmbraceSpan? = null,
        startTimeMs: Long? = null,
        type: EmbType = EmbType.Performance.Default,
        internal: Boolean = true,
        private: Boolean = false,
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        parentSpanContext: SpanContext? = null,
        startAction: (SpanStartAction.() -> Unit)? = null,
    ): EmbraceSdkSpan

    /**
     * Records a span around the execution of the given lambda. If the lambda throws an uncaught exception, it will be recorded as a
     * [ErrorCodeAttribute.Failure]. The span will be the provided name, and the appropriate prefix will be prepended to it if [internal]
     * is true.
     */
    fun <T> recordSpan(
        name: String,
        parent: EmbraceSpan? = null,
        type: EmbType = EmbType.Performance.Default,
        internal: Boolean = true,
        private: Boolean = false,
        attributes: Map<String, Any> = emptyMap(),
        events: List<SpanEvent> = emptyList(),
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        code: () -> T,
    ): T

    /**
     * Record a completed span for an operation with the given start and end times. Returns true if the span was recorded, false if it
     * wasn't.
     */
    fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        parent: EmbraceSpan? = null,
        type: EmbType = EmbType.Performance.Default,
        internal: Boolean = true,
        private: Boolean = false,
        attributes: Map<String, Any> = emptyMap(),
        events: List<SpanEvent> = emptyList(),
        errorCode: ErrorCodeAttribute? = null,
    ): Boolean

    /**
     * Return the [EmbraceSpan] corresponding to the given spanId if it is active or it has completed in the current session
     */
    fun getSpan(spanId: String): EmbraceSpan?
}
