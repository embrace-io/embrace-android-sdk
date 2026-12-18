
package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.payload.Link
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData

/**
 * An [EmbraceSpan] that has additional functionality to be used internally by the SDK
 */
interface EmbraceSdkSpan : EmbraceSpan {

    /**
     * Internal, non-deprecated equivalent of [EmbraceSpan.start].
     */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun start(startTimeMs: Long?): Boolean

    /**
     * Stop the span with the given [ErrorCodeAttribute], the SDK's internal error-code representation. The public
     * [EmbraceSpan.stop] converts from the public [io.embrace.android.embracesdk.spans.ErrorCode] and delegates here, so
     * internal callers should use this directly to avoid a redundant round-trip conversion.
     */
    fun stopWithErrorCode(errorCode: ErrorCodeAttribute?, endTimeMs: Long? = null): Boolean

    /**
     * Stops recording this span without ending it, so it is never exported, and stops tracking it. Returns true if the span
     * was recording.
     */
    fun discard(): Boolean

    /**
     * Create a new context object based in this span and its parent's context. This can be used for the parent context for a new span
     * with this span as its parent.
     */
    fun asNewContext(): Context?

    /**
     * Get the W3C Traceparent representation for the span, which uniquely identifies it, if it has started, or null otherwise.
     */
    fun asW3cTraceParent(): String?

    /**
     * Create a snapshot of the current state of the object
     */
    fun snapshot(): Span?

    /**
     * Checks to see if the given span has a particular [EmbraceAttribute]
     */
    fun hasEmbraceAttribute(embraceAttribute: EmbraceAttribute): Boolean

    /**
     * Get the value of the attribute with the given key. Returns null if the attribute does not exist.
     */
    fun getSystemAttribute(key: String): Any?

    /**
     * Set the value of the attribute with the given key, overwriting the original value if it's already set
     */
    fun setSystemAttribute(key: String, value: Any)

    /**
     * Add the given key value pair as a system attribute to ths span
     */
    fun addSystemAttribute(key: String, value: Any)

    /**
     * Remove the system attribute with the given key name
     */
    fun removeSystemAttribute(key: String)

    /**
     * Add a system event to the span that will be subjected to a different maximum than typical span events.
     */
    fun addSystemEvent(
        name: String,
        timestampMs: Long?,
        attributes: Map<String, Any>?,
    ): Boolean

    fun getStartTimeMs(): Long?

    /**
     * Add a system link to the span that will subjected to a different maximum than typical links.
     */
    fun addSystemLink(
        linkedSpanContext: SpanContext,
        type: LinkType,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean

    /**
     * Add a custom link to the span with the given OTel [SpanContext].
     */
    fun addLink(
        linkedSpanContext: SpanContext,
        attributes: Map<String, Any> = emptyMap(),
    ): Boolean

    /**
     * Returns a read-only view of the attributes
     */
    fun attributes(): Map<String, Any>

    /**
     * Retrieves the span name
     */
    fun name(): String

    /**
     * Retrieves the span kind
     */
    val spanKind: SpanKind

    /**
     * The span status
     */
    var status: StatusData

    /**
     * Retrieves the span events
     */
    fun events(): List<SpanEvent>

    /**
     * Retrieves the span links
     */
    fun links(): List<Link>

    /**
     * Whether this span ends when the app goes to the background, decided when it is created so that a trace follows its
     * root whatever state the ancestors are in by then.
     */
    val terminatesOnBackground: Boolean
}

private val embraceSpanContextKey: ContextKey<EmbraceSdkSpan> = ContextKey.create("embrace-span-key")

fun Context.getEmbraceSpan(): EmbraceSdkSpan? = get(embraceSpanContextKey)

/**
 * Whether a span created in this parent context with [autoTerminationMode] ends when the app goes to the background. Only
 * a trace's root decides: a span with an Embrace parent takes the parent's decision, and any other span is a root and
 * takes its own mode.
 */
fun Context.terminatesOnBackground(autoTerminationMode: AutoTerminationMode): Boolean =
    getEmbraceSpan()?.terminatesOnBackground ?: (autoTerminationMode == AutoTerminationMode.OnBackground)

fun EmbraceSdkSpan.createContext(): Context {
    val newParentContext = asNewContext() ?: Context.root()
    return newParentContext.set(embraceSpanContextKey, this)
}
