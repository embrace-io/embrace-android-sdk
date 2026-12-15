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
     * Edits the state with [action] like [update], but schedules its write as soon as the store may write, rather
     * than letting it wait to be batched with later updates. Use it for a change that, if lost to a process death,
     * would make the next launch misreport the dead process's telemetry. It does not block the calling thread.
     */
    fun updateImmediately(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState

    /**
     * Persists any update that hasn't been written yet, blocking the calling thread until it is.
     */
    fun flush()
}
