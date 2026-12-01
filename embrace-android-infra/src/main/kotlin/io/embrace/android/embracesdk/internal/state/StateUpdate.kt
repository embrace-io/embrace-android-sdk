package io.embrace.android.embracesdk.internal.state

/**
 * One report of a state's value, as its data source emits it.
 *
 * @param declaration the declaration of the data source making the report
 * @param value the reported value
 * @param timestampMs when the value took effect, by the SDK's clock
 * @param attributes attributes for this update's change record, filtered by the declared keys
 * @param droppedCount number of transitions the caller skipped since its previous update; 0 if none or unknown
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timestampMs: Long,
    val attributes: Map<String, String> = emptyMap(),
    val droppedCount: Int = 0,
)
