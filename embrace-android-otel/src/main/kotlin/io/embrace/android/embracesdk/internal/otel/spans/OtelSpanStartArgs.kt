package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.otel.state.SPAN_STATE_HOLD_KEY
import io.embrace.android.embracesdk.internal.otel.state.SpanStateHold
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.rootContext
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
    val parentContext: Context = parentCtx ?: rootContext()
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
     * Starts the span. [stateSeq] is written on it before any processor sees it start, and [stateHold] travels to the app's
     * processors in the parent context.
     */
    fun startSpan(startTimeMs: Long, stateSeq: Long? = null, stateHold: SpanStateHold? = null): Span {
        val action = when (stateSeq) {
            null -> spanCreationAction
            else -> {
                val base = spanCreationAction
                val linked: SpanCreationAction.() -> Unit = {
                    base?.invoke(this)
                    setLongAttribute(StateAttributes.SEQ, stateSeq)
                }
                linked
            }
        }
        return tracer.startSpan(
            name = initialSpanName,
            parentContext = stateHold?.let { parentContext.set(SPAN_STATE_HOLD_KEY, it) } ?: parentContext,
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
