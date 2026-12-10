package io.embrace.android.embracesdk.spans

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.context.SpanContext
import java.util.concurrent.TimeUnit

/**
 * The public API used to add traces to your application. Note that [recordCompletedSpan] can be used before the SDK is initialized.
 * The actual trace won't be recorded until the SDK is started, but it's safe to use this prior to SDK initialization.
 *
 * A `parent` can be an [EmbraceSpan], which must have started, or the [SpanContext] of a span created elsewhere.
 *
 * Convert an OTel span context with `toEmbraceSpanContext()`. For a remote parent, extract it
 * from a `traceparent` header with OTel's W3C trace context propagator, or build it with `createSpanContext()`.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface TracingApi {

    /**
     * Create an [EmbraceSpan] with the given name and parent. Passing in a parent that is null result in a new trace with this
     * [EmbraceSpan] as its root. Returns a no-op instance if a span cannot be created, e.g if the parent has not been started,
     * the name is invalid, or some other factor due to the current conditions of the SDK.
     *
     * Note: the [EmbraceSpan] created will not be started. For a method that creates and starts the span, use [startSpan]
     */
    @Deprecated("Use startSpan() instead.", ReplaceWith("startSpan(name, parent, autoTerminationMode = autoTerminationMode)"))
    public fun createSpan(
        name: String,
        parent: SpanContext? = null,
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
    ): EmbraceSpan

    /**
     * Create, start, and return a new [EmbraceSpan] with the given name, parent, and start time (epoch time in milliseconds).
     * Returns a noop instance if the span cannot be created or started, like if the parent has not been started.
     * [configure] optionally configures the span before it starts so that samplers can see its attributes and links.
     */
    public fun startSpan(
        name: String,
        parent: SpanContext? = null,
        startTimeMs: Long? = null,
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        configure: (SpanStartDsl.() -> Unit)? = null,
    ): EmbraceSpan

    /**
     * Execute the given block of code and record a new span around it with the given parent with optional attributes and list
     * of [EmbraceSpanEvent]. Passing in a parent that is null will result in a new trace with the new span as its root. If the span
     * cannot be created, the block of code will still run and return correctly. If an exception or error is thrown inside the block,
     * the span will end at the point of the throw and the
     * [Throwable] will be rethrown.
     */
    @Suppress("DEPRECATION")
    @Deprecated("Use recordSpan() with configure instead.", level = DeprecationLevel.HIDDEN)
    public fun <T> recordSpan(
        name: String,
        parent: SpanContext? = null,
        attributes: Map<String, Any> = emptyMap(),
        events: List<EmbraceSpanEvent> = emptyList(),
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        code: () -> T,
    ): T = recordSpan(
        name = name,
        parent = parent,
        autoTerminationMode = autoTerminationMode,
        configure = if (attributes.isEmpty()) {
            null
        } else {
            { attributes.forEach { setAttribute(it.key, it.value) } }
        },
    ) { span ->
        events.forEach { span.addEvent(it.name, TimeUnit.NANOSECONDS.toMillis(it.timestampNanos), it.attributes) }
        code()
    }

    /**
     * Execute [code] and record a new span around it with the given name and parent. Passing in a parent that is null will result in
     * a new trace with the new span as its root. [configure] optionally configures the span before it starts so that samplers can see
     * its attributes and links. [code] receives the span, which is a no-op instance if the span cannot be created, and still runs
     * and returns correctly. If [code] throws, the span ends at the point of the throw and the [Throwable] is rethrown.
     */
    public fun <T> recordSpan(
        name: String,
        parent: SpanContext? = null,
        autoTerminationMode: AutoTerminationMode = AutoTerminationMode.None,
        configure: (SpanStartDsl.() -> Unit)? = null,
        code: (EmbraceSpan) -> T,
    ): T

    /**
     * Record a span with the given name, error code, parent, start time, and end time (epoch time in milliseconds). Passing in a parent
     * that is null will result in a new trace with the new span as its root. A non-null [ErrorCode] can be passed in to denote the
     * operation the span represents was ended unsuccessfully under the stated circumstances. You can also pass in a [Map]
     * with [String] keys to be used as the attributes of the recorded span, or a [List] of [EmbraceSpanEvent] to be used
     * as the events of the recorded span.
     */
    @Suppress("DEPRECATION")
    @Deprecated("Use recordCompletedSpan() with action instead.")
    public fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode? = null,
        parent: SpanContext? = null,
        attributes: Map<String, Any> = emptyMap(),
        events: List<EmbraceSpanEvent> = emptyList(),
    ): Boolean = recordCompletedSpan(
        name = name,
        startTimeMs = startTimeMs,
        endTimeMs = endTimeMs,
        errorCode = errorCode,
        parent = parent,
        action = if (attributes.isEmpty() && events.isEmpty()) {
            null
        } else {
            {
                attributes.forEach { setAttribute(it.key, it.value) }
                events.forEach { addEvent(it.name, TimeUnit.NANOSECONDS.toMillis(it.timestampNanos), it.attributes) }
            }
        },
    )

    /**
     * Record a span with the given name, error code, parent, start time, and end time (epoch time in milliseconds). Passing in a parent
     * that is null will result in a new trace with the new span as its root. A non-null [ErrorCode] can be passed in to denote the
     * operation the span represents was ended unsuccessfully under the stated circumstances. [action] optionally adds attributes,
     * events, and links to the span before it ends.
     */
    public fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode? = null,
        parent: SpanContext? = null,
        action: (SpanDsl.() -> Unit)? = null,
    ): Boolean

    /**
     * Return the [EmbraceSpan] corresponding to the given [spanId] if it is active or it has completed in the current session.
     * Returns null if a span corresponding to the given [spanId] cannot be found, which can happen if this span never existed or
     * if was completed in a prior session.
     *
     * Deprecated: retain the [EmbraceSpan] returned when the span is started, or register a SpanProcessor to observe spans.
     * If neither fits your use-case, please contact Embrace with feedback.
     */
    @Deprecated(
        "Retain the EmbraceSpan returned when starting a span, or use a SpanProcessor instead. " +
            "If neither fits your use-case, please contact Embrace with feedback.",
    )
    public fun getSpan(spanId: String): EmbraceSpan?
}
