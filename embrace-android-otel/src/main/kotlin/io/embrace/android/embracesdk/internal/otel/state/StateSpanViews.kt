package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Carries a span's [SpanStateHold] from where the SDK starts it to the processors that see it start.
 */
val SPAN_STATE_HOLD_KEY: ContextKey<SpanStateHold> = createContextKey("emb-span-state-hold")

/**
 * Span data with the verbose state values added, for an app's own exporters. The span itself never carries them.
 */
internal class StateValuesSpanData(
    private val delegate: SpanData,
    extra: Map<String, String>,
) : SpanData by delegate {
    override val attributes: Map<String, Any> = delegate.attributes + extra
}

/**
 * What an app's span processor is handed for a live span: writes go to the span, except under the state stem, and in the
 * verbose rendering reads also show the state values.
 */
internal class StateSpanView(
    private val delegate: ReadWriteSpan,
    private val hold: SpanStateHold?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() = hold?.let { delegate.attributes + it.verboseValues() } ?: delegate.attributes

    override fun toSpanData(): SpanData =
        hold?.let { StateValuesSpanData(delegate.toSpanData(), it.verboseValues()) } ?: delegate.toSpanData()

    override fun setStringAttribute(key: String, value: String) {
        if (!StateAttributes.isUnderStem(key)) delegate.setStringAttribute(key, value)
    }

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (!StateAttributes.isUnderStem(key)) delegate.setBooleanAttribute(key, value)
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (!StateAttributes.isUnderStem(key)) delegate.setLongAttribute(key, value)
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (!StateAttributes.isUnderStem(key)) delegate.setDoubleAttribute(key, value)
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (!StateAttributes.isUnderStem(key)) delegate.setBooleanListAttribute(key, value)
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (!StateAttributes.isUnderStem(key)) delegate.setStringListAttribute(key, value)
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (!StateAttributes.isUnderStem(key)) delegate.setLongListAttribute(key, value)
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (!StateAttributes.isUnderStem(key)) delegate.setDoubleListAttribute(key, value)
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (!StateAttributes.isUnderStem(key)) delegate.setByteArrayAttribute(key, value)
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (!StateAttributes.isUnderStem(key)) delegate.setAnyValueAttribute(key, value)
    }
}

/**
 * What an app's span processor is handed for an ended span.
 */
internal class StateEndedSpanView(
    private val delegate: ReadableSpan,
    private val hold: SpanStateHold?,
) : ReadableSpan by delegate {

    override val attributes: Map<String, Any>
        get() = hold?.let { delegate.attributes + it.verboseValues() } ?: delegate.attributes

    override fun toSpanData(): SpanData =
        hold?.let { StateValuesSpanData(delegate.toSpanData(), it.verboseValues()) } ?: delegate.toSpanData()
}

/**
 * Wraps one of the app's span processors so that it is handed state-aware views.
 */
internal class StateAwareSpanProcessor(
    private val delegate: SpanProcessor,
    private val state: StateOtel,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        val hold = state.holds?.let { holds ->
            parentContext.get(SPAN_STATE_HOLD_KEY)?.also { holds[span.spanContext.spanId] = it }
        }
        delegate.onStart(StateSpanView(span, hold), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(StateSpanView(span, state.holds?.get(span.spanContext.spanId)))
    }

    override fun onEnd(span: ReadableSpan) {
        delegate.onEnd(StateEndedSpanView(span, state.holds?.get(span.spanContext.spanId)))
    }
}

/**
 * Runs after every app span processor and lets go of the SDK's hold on an ended span's values.
 */
internal class StateHoldReleasingProcessor(private val state: StateOtel) : SpanProcessor {
    override fun onStart(span: ReadWriteSpan, parentContext: Context) {}
    override fun onEnding(span: ReadWriteSpan) {}
    override fun onEnd(span: ReadableSpan) {
        state.holds?.remove(span.spanContext.spanId)
    }

    override fun isStartRequired(): Boolean = false
    override fun isOnEndingRequired(): Boolean = false
    override fun isEndRequired(): Boolean = true
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
