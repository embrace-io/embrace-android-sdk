package io.embrace.android.embracesdk.internal.state

/**
 * One state update emitted on the event bus by a state's data source.
 */
data class StateUpdate(
    val declaration: StateDeclaration,
    val value: String,
    val isSystem: Boolean,
    val timestampMs: Long,
    val attributes: Map<String, String> = emptyMap(),
    val droppedByInstrumentation: Int = 0,
)
