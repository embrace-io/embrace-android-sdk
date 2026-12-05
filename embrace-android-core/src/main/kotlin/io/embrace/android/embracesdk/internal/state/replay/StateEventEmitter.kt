package io.embrace.android.embracesdk.internal.state.replay

/**
 * Builds and emits one event for an app's own exporters.
 */
fun interface StateEventEmitter {
    fun emit(event: StateEvent)
}
