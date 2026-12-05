package io.embrace.android.embracesdk.internal.state.declaration

import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * An update posted by a data source to the recorder: either a new value or a repeat carrying drop counts.
 *
 * [attributes] describe the previous value, in insertion order. [droppedChanges] counts transitions the instrumentation missed
 * since its previous update.
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timestampMs: Long,
    val attributes: Map<String, String>,
    val droppedChanges: Int,
)
