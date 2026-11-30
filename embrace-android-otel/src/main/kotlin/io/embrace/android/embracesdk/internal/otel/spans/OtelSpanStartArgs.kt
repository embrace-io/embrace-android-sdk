package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanCreationAction
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.Tracer

/**
 * Wrapper for the SpanBuilder that stores the input data so that they can be accessed
 */
class OtelSpanStartArgs(
    name: String,
    val type: EmbType,
    val internal: Boolean,
    private: Boolean,
    private val tracer: Tracer,
    val terminationMode: SpanTerminationMode = SpanTerminationMode.None,
    parentCtx: Context? = null,
    val startTimeMs: Long? = null,
    val spanKind: SpanKind? = null,
    val openTelemetry: OpenTelemetry,
) {
    val parentContext: Context = parentCtx ?: openTelemetry.context.root()
    val initialSpanName: String = name.prependEmbracePrefix(internal)

    val embraceAttributes = mutableListOf<EmbraceAttribute>(type)

    // a null action lets the tracer skip allocating span creation state for non-private spans
    private val spanCreationAction: (SpanCreationAction.() -> Unit)? = if (private) markPrivate else null

    init {
        if (private) {
            embraceAttributes.add(PrivateSpan)
        }
    }

    private fun String.prependEmbracePrefix(internal: Boolean): String {
        return if (internal) {
            toEmbraceObjectName()
        } else {
            this
        }
    }

    /**
     * Starts the span at [startTimeMs]. A [stateSequence] above zero is the number of the last app state change before that
     * time, and is put on the span as it is created so that it is there before any processor sees the span start.
     */
    fun startSpan(startTimeMs: Long, stateSequence: Long = 0L): Span {
        val action = if (stateSequence > 0L) {
            val base = spanCreationAction
            val linked: SpanCreationAction.() -> Unit = {
                base?.invoke(this)
                setLongAttribute(StateAttributes.SEQ, stateSequence)
            }
            linked
        } else {
            spanCreationAction
        }
        return tracer.startSpan(
            name = initialSpanName,
            parentContext = parentContext,
            spanKind = spanKind ?: SpanKind.INTERNAL,
            startTimestamp = startTimeMs.millisToNanos(),
            action = action,
        )
    }

    private companion object {
        val markPrivate: SpanCreationAction.() -> Unit = {
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
    }
}
