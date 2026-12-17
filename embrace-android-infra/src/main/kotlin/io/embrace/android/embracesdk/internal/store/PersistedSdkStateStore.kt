package io.embrace.android.embracesdk.internal.store

/**
 * Holds the SDK's mutable state that is read during SDK init.
 */
interface PersistedSdkStateStore {

    /**
     * Returns the current state.
     */
    fun snapshot(): PersistedSdkState

    /**
     * Edits the state with [action] and persists the returned result. The editor starts from the current
     * state, so values that aren't updated still retain their current value.
     */
    fun update(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState

    /**
     * Writes any update not yet written as soon as the store may write, rather than letting it wait to be batched with later
     * updates. Calls made while an earlier call's write is still queued share that write. Unlike [flush], it writes in the
     * background and does not block the calling thread.
     *
     * Call it after updating state that identifies or attributes telemetry, such as the user session and its part index, the
     * app-version scope, the hosted SDK's version and build ID, or the React Native bundle, ahead of any write that depends on
     * it. Call it too after a change to the user ID, which the app sets once and the SDK carries into later launches, when the
     * value actually changes. Leave to the batch state that is re-derived or superseded, such as last activity, and permanent
     * session properties, which an app can set many of in a burst: a native crash or a kill can lose up to the batch delay of
     * them, by design.
     */
    fun writeSoon()

    /**
     * Persists any update that hasn't been written yet, blocking the calling thread until it is.
     */
    fun flush()
}
