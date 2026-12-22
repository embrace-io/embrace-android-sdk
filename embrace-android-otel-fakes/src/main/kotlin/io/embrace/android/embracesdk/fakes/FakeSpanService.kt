package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.OtelSpanStartArgs
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.createContext
import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.SpanDsl
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span

class FakeSpanService : SpanService {

    val createdSpans: MutableList<FakeEmbraceSdkSpan> = mutableListOf()

    private val knownSpans: MutableMap<String, EmbraceSpan> = mutableMapOf()

    override fun createSpan(
        name: String,
        parent: SpanContext?,
        type: EmbType,
        internal: Boolean,
        private: Boolean,
        autoTerminationMode: AutoTerminationMode,
        startAction: (SpanStartDsl.() -> Unit)?,
    ): EmbraceSdkSpan = FakeEmbraceSdkSpan(
        name = name,
        parentContext = (parent as? EmbraceSdkSpan)?.createContext()
            ?: fakeOpenTelemetry(OtelSdkMode.REGULAR).run {
                parent?.let { Span.storeInContext(Context.root(), Span.nonRecording(it.toOtelSpanContext())) } ?: Context.root()
            },
        type = type,
        internal = internal,
        private = private,
        autoTerminationMode = autoTerminationMode
    ).apply {
        createdSpans.add(this)
    }

    override fun createSpan(
        otelSpanStartArgs: OtelSpanStartArgs,
    ): EmbraceSdkSpan {
        return FakeEmbraceSdkSpan(
            name = otelSpanStartArgs.initialSpanName,
            parentContext = otelSpanStartArgs.parentContext,
            type = otelSpanStartArgs.embraceAttributes.filterIsInstance<EmbType>().single(),
            internal = otelSpanStartArgs.internal,
            private = otelSpanStartArgs.embraceAttributes.contains(PrivateSpan),
            autoTerminationMode = otelSpanStartArgs.autoTerminationMode,
            otelSpanStartArgs = otelSpanStartArgs
        ).apply {
            createdSpans.add(this)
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
        return code(NoopEmbraceSdkSpan)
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
        createdSpans.add(
            FakeEmbraceSdkSpan(
                name = name,
                parentContext = Context.root(),
                type = type,
                internal = internal,
                private = private,
            ).apply {
                start(startTimeMs)
                attributes.forEach { (key, value) -> setAttribute(key, value) }
                events.forEach {
                    addEvent(it.name, it.timestampNanos, it.attributes)
                }
                action?.invoke(this)
                stopWithErrorCode(errorCode, endTimeMs)
            }
        )
        return true
    }

    override fun getSpan(spanId: String): EmbraceSpan? = knownSpans[spanId]

    fun addKnownSpan(span: EmbraceSpan) {
        knownSpans[checkNotNull(span.spanId)] = span
    }
}
