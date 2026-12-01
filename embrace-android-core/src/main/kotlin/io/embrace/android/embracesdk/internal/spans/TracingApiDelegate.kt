package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.toErrorCodeAttribute
import io.embrace.android.embracesdk.internal.otel.spans.toSpanEvent
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.embrace.android.embracesdk.spans.TracingApi

class TracingApiDelegate(
    private val spanService: SpanService,
) : TracingApi {

    @Deprecated("Use startSpan() instead.", ReplaceWith("startSpan(name, parent, autoTerminationMode = autoTerminationMode)"))
    override fun createSpan(
        name: String,
        parent: SpanContext?,
        autoTerminationMode: AutoTerminationMode,
    ): EmbraceSpan =
        spanService.createSpan(
            name = name,
            parent = parent,
            internal = false,
            autoTerminationMode = autoTerminationMode,
        )

    override fun startSpan(
        name: String,
        parent: SpanContext?,
        startTimeMs: Long?,
        autoTerminationMode: AutoTerminationMode,
        action: (SpanStartDsl.() -> Unit)?,
    ): EmbraceSpan =
        spanService.startSpan(
            name = name,
            parent = parent,
            startTimeMs = startTimeMs,
            internal = false,
            autoTerminationMode = autoTerminationMode,
            startAction = action,
        )

    override fun <T> recordSpan(
        name: String,
        parent: SpanContext?,
        attributes: Map<String, Any>,
        events: List<EmbraceSpanEvent>,
        autoTerminationMode: AutoTerminationMode,
        code: () -> T,
    ): T = spanService.recordSpan(
        name = name,
        parent = parent,
        internal = false,
        attributes = attributes,
        events = events.map { it.toSpanEvent() },
        autoTerminationMode = autoTerminationMode,
        code = code,
    )

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        parent: SpanContext?,
        attributes: Map<String, Any>,
        events: List<EmbraceSpanEvent>,
    ): Boolean = spanService.recordCompletedSpan(
        name = name,
        startTimeMs = startTimeMs,
        endTimeMs = endTimeMs,
        parent = parent,
        internal = false,
        attributes = attributes,
        events = events.map { it.toSpanEvent() },
        errorCode = errorCode?.toErrorCodeAttribute(),
    )

    override fun getSpan(spanId: String): EmbraceSpan? = spanService.getSpan(spanId = spanId)
}
