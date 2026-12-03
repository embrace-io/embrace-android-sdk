package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

private val startStateKey: ContextKey<StateSnapshot> = createContextKey("embrace-span-start-state")
private val stateValuesKey: ContextKey<SpanStateValues> = createContextKey("embrace-span-state-values")

/**
 * The snapshot that held as the span being started in this context began. It travels in the context a span is started
 * with because that is the one thing every span processor is handed as a span starts, before the span can be asked.
 */
internal fun Context.getSpanStartState(): StateSnapshot? = get(startStateKey)

/**
 * The values the span being started in this context shows the app's own processors, where it shows any.
 */
internal fun Context.getSpanStateValues(): SpanStateValues? = get(stateValuesKey)

internal fun Context.withSpanState(start: StateSnapshot, values: SpanStateValues?): Context {
    val context = set(startStateKey, start)
    return if (values == null) context else context.set(stateValuesKey, values)
}
