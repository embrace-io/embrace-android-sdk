package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan

/**
 * Wraps a span processor the app registered. The span it is handed refuses any attribute under the stem reserved for app state,
 * and, where [values] is given, shows the state values the span started and ended under, at whatever moment it is read.
 */
internal class StateSpanProcessor(
    private val delegate: SpanProcessor,
    private val values: SpanStateValues?,
) : SpanProcessor by delegate {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        delegate.onStart(StateGuardedSpan(span, values?.viewOf(span)), parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        delegate.onEnding(StateGuardedSpan(span, values?.viewOf(span)))
    }

    override fun onEnd(span: ReadableSpan) {
        if (values == null) {
            delegate.onEnd(span)
            return
        }
        // fixed before the app's code runs, so that it holds however long that code takes and whether or not it looks
        val view = values.viewOf(span)
        view.settleEndOf(span)
        delegate.onEnd(StateShowingSpan(span, view))
    }
}

/**
 * Settles what a span ended under and stops tracking it. Must be registered after every other processor, so that it runs last.
 */
internal class SpanStateReleaseProcessor(private val values: SpanStateValues) : SpanProcessor {

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
    }

    override fun onEnding(span: ReadWriteSpan) {
    }

    override fun onEnd(span: ReadableSpan) {
        values.onEnd(span)
    }

    override fun isStartRequired(): Boolean = false
    override fun isEndRequired(): Boolean = true
    override fun isOnEndingRequired(): Boolean = false
    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * A finished span as an app's own processor or exporter sees it, with [shown] added to its attributes. The values live in this
 * object, so they last for as long as whatever was handed it holds on to it.
 */
internal class StateShowingSpanData(
    private val delegate: SpanData,
    private val shown: Map<String, Any>,
) : SpanData by delegate {
    override val attributes: Map<String, Any> get() = delegate.attributes + shown
}

/**
 * A finished span as a processor of the app's sees it, with its state values beside its own attributes.
 */
private class StateShowingSpan(
    private val delegate: ReadableSpan,
    private val view: SpanStateView,
) : ReadableSpan by delegate {
    override val attributes: Map<String, Any> get() = view.beside(delegate.attributes)
    override fun toSpanData(): SpanData = view.beside(delegate.toSpanData())
}

/**
 * Wrapper around a writable span, given to processors the app registered. Writes pass through to the wrapped span unless
 * the attribute key falls under the prefix reserved for app state, in which case they are rejected. Where [view] is given, the
 * span's state values show beside its own attributes whenever they are read, also by a processor that kept this object.
 */
private class StateGuardedSpan(
    private val delegate: ReadWriteSpan,
    private val view: SpanStateView?,
) : ReadWriteSpan by delegate {

    override val attributes: Map<String, Any>
        get() = if (view == null) delegate.attributes else view.beside(delegate.attributes)

    override fun toSpanData(): SpanData = if (view == null) delegate.toSpanData() else view.beside(delegate.toSpanData())

    override fun setBooleanAttribute(key: String, value: Boolean) {
        if (allowed(key)) {
            delegate.setBooleanAttribute(key, value)
        }
    }

    override fun setStringAttribute(key: String, value: String) {
        if (allowed(key)) {
            delegate.setStringAttribute(key, value)
        }
    }

    override fun setLongAttribute(key: String, value: Long) {
        if (allowed(key)) {
            delegate.setLongAttribute(key, value)
        }
    }

    override fun setDoubleAttribute(key: String, value: Double) {
        if (allowed(key)) {
            delegate.setDoubleAttribute(key, value)
        }
    }

    override fun setBooleanListAttribute(key: String, value: List<Boolean>) {
        if (allowed(key)) {
            delegate.setBooleanListAttribute(key, value)
        }
    }

    override fun setStringListAttribute(key: String, value: List<String>) {
        if (allowed(key)) {
            delegate.setStringListAttribute(key, value)
        }
    }

    override fun setLongListAttribute(key: String, value: List<Long>) {
        if (allowed(key)) {
            delegate.setLongListAttribute(key, value)
        }
    }

    override fun setDoubleListAttribute(key: String, value: List<Double>) {
        if (allowed(key)) {
            delegate.setDoubleListAttribute(key, value)
        }
    }

    override fun setByteArrayAttribute(key: String, value: ByteArray) {
        if (allowed(key)) {
            delegate.setByteArrayAttribute(key, value)
        }
    }

    override fun setAnyValueAttribute(key: String, value: AnyValue) {
        if (allowed(key)) {
            delegate.setAnyValueAttribute(key, value)
        }
    }

    private fun allowed(key: String): Boolean = !StateAttributes.isUnderStem(key)
}
