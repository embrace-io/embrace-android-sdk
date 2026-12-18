package io.embrace.android.embracesdk.internal.store

/**
 * Edits the state with [action] and writes it soon rather than with the batch, for a change the next launch relies on.
 */
fun PersistedSdkStateStore.updateAndWriteSoon(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState =
    update(action).also { writeSoon() }
