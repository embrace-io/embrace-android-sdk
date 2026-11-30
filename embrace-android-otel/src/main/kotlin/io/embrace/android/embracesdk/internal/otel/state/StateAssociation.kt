package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamps
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * How much of app state an app's own OpenTelemetry processors and exporters are given on spans and on change events.
 */
enum class StateRendering {

    /**
     * Spans carry only the numbers that place them among the changes, and a change event carries only its own change.
     */
    ASSOCIATION,

    /**
     * Additionally inlines all state values on spans and on change events, sparing the consumer any lookup.
     */
    VERBOSE,
}

/**
 * What the OpenTelemetry pipeline needs in order to tie telemetry to app state. It only exists where the newer state model is on.
 */
class StateAssociation(
    val snapshots: StateSnapshotSource,
    val deadProcessStamps: DeadProcessStateStamps,

    /**
     * The rendering the app asked for, or null to pick one from what the app has registered to receive telemetry.
     */
    val requestedRendering: StateRendering? = null,
)

private val stateEventContextKey: ContextKey<Boolean> = createContextKey("embrace-state-event-key")

/**
 * Marks a context as one that a state event is emitted with. Such a record is meant for an app's own log receivers alone, and
 * it is recognised by this mark only, never by anything an app could put on a log itself.
 */
fun Context.forStateEvent(): Context = set(stateEventContextKey, true)

fun Context.isForStateEvent(): Boolean = get(stateEventContextKey) == true
