package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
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
     * Starts the span at [startTimeMs] under [context]. A non-null [stateSeq] is set as an attribute before onStart runs, so every
     * processor sees it.
     */
    fun startSpan(startTimeMs: Long, stateSeq: Long? = null, context: Context = parentContext): Span {
        val creationAction = spanCreationAction
        val action: (SpanCreationAction.() -> Unit)? = if (stateSeq == null) {
            creationAction
        } else {
            {
                creationAction?.invoke(this)
                setLongAttribute(StateAttributes.SEQ, stateSeq)
            }
        }
        return tracer.startSpan(
            name = initialSpanName,
            parentContext = context,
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
