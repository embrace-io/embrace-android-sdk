package io.embrace.android.embracesdk.spans

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.context.TraceFlags
import io.embrace.android.embracesdk.context.TraceState

/**
 * Represents a Span that can be started and stopped with the appropriate [ErrorCode] if applicable. This wraps the OpenTelemetry Span
 * by adding an additional layer for local validation
 *
 * Attribute values keep their type where OTel has a matching attribute type (for example String, Boolean, Long, Double, or a List
 * of one of those). Any other value is set as a String. The type is only kept for OTel exporters: the value is still sent to
 * Embrace as a String.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface EmbraceSpan : SpanDsl, SpanContext {

    /**
     * The span context for this [EmbraceSpan] instance. This is invalid if the span has not been started or is a no-op span,
     * in which case its IDs are all zeros. Check [isValid] rather than the IDs to tell whether the span is real.
     */
    public val spanContext: SpanContext

    /**
     * ID of the Trace that this Span belongs to. This is never null: a span that has not been started, or a no-op span, returns
     * an all-zero ID. Check [isValid] rather than comparing against null.
     */
    override val traceId: String get() = spanContext.traceId

    override val traceIdBytes: ByteArray get() = spanContext.traceIdBytes

    /**
     * ID of the Span. This is never null: a span that has not been started, or a no-op span, returns an all-zero ID. Check
     * [isValid] rather than comparing against null.
     */
    override val spanId: String get() = spanContext.spanId

    override val spanIdBytes: ByteArray get() = spanContext.spanIdBytes

    override val traceFlags: TraceFlags get() = spanContext.traceFlags

    override val isValid: Boolean get() = spanContext.isValid

    override val isRemote: Boolean get() = spanContext.isRemote

    override val traceState: TraceState get() = spanContext.traceState

    /**
     * Returns true if and only if this Span has been started and has not been stopped
     */
    public val isRecording: Boolean

    /**
     * The Span that is the parent of this Span. If this is null, it means this Span is the root
     * of the Trace _or_ a remote parent.
     */
    public val parent: EmbraceSpan?

    /**
     * The auto termination mode this span was created with. [AutoTerminationMode.OnBackground] has no effect on a child
     * span: whether a child ends when the app goes to the background depends only on its trace's root, as
     * [AutoTerminationMode.OnBackground] describes. [AutoTerminationMode.Timeout] applies to any span.
     */
    public val autoTerminationMode: AutoTerminationMode

    /**
     * Start recording of the Span with the given start time. Returns true if this call triggered the start of the recording.
     * Returns false if the Span has already been started or has been stopped.
     */
    @Deprecated("Use TracingApi.startSpan() to create a span that is already started.")
    public fun start(startTimeMs: Long? = null): Boolean

    /**
     * End the recording of the Span with an [ErrorCode] at the specific time, a non-null value indicating an unsuccessful completion of
     * the underlying operation with the given reason. Returns true if this call triggered the ending of the recording. Returns false if
     * the Span has not been started or if it has already been ended.
     */
    public fun end(
        errorCode: ErrorCode? = null,
        endTimeMs: Long? = null,
    ): Boolean

    /**
     * Equivalent to [end].
     */
    @Deprecated("Use end() instead.", ReplaceWith("end(errorCode, endTimeMs)"))
    public fun stop(
        errorCode: ErrorCode? = null,
        endTimeMs: Long? = null,
    ): Boolean = end(errorCode, endTimeMs)

    /**
     * Set the name of the span. Returns false if the update was not successful, like when it has already been stopped
     */
    public fun setName(name: String): Boolean

    /**
     * Equivalent to [setName].
     */
    @Deprecated("Use setName() instead.", ReplaceWith("setName(newName)"))
    public fun updateName(newName: String): Boolean = setName(newName)
}
