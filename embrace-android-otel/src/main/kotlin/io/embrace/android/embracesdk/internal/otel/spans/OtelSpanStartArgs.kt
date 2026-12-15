package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.SpanStartDsl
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
    val autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
    parentCtx: Context? = null,
    val startTimeMs: Long? = null,
    val spanKind: SpanKind? = null,
    val spanType: String? = null,
    val openTelemetry: OpenTelemetry,
    val startAction: (SpanStartDsl.() -> Unit)? = null,
) {
    val parentContext: Context = parentCtx ?: Context.root()
    val initialSpanName: String = name.prependEmbracePrefix(internal)

    val embraceAttributes = mutableListOf<EmbraceAttribute>(type)

    private val isPrivate: Boolean = private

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

    fun startSpan(startTimeMs: Long, creationAction: (SpanCreationAction.() -> Unit)? = null): Span {
        val action: (SpanCreationAction.() -> Unit)? = when {
            creationAction == null -> if (isPrivate) markPrivate else null
            isPrivate -> {
                {
                    markPrivate()
                    creationAction()
                }
            }
            else -> creationAction
        }
        return tracer.startSpan(
            name = initialSpanName,
            parentContext = parentContext,
            spanKind = spanKind ?: SpanKind.INTERNAL,
            startTimestamp = startTimeMs.millisToNanos(),
            spanType = spanType,
            action = action,
        )
    }

    private companion object {
        val markPrivate: SpanCreationAction.() -> Unit = {
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
    }
}
