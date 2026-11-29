package io.embrace.android.embracesdk.internal.state

/**
 * The attribute keys that carry one state's value, built once for the state and shared by every snapshot that holds it.
 */
class StateKeys(val name: String) {
    val value: String = StateAttributes.VALUE_PREFIX + name
    val valueType: String = StateAttributes.VALUE_TYPE_PREFIX + name
    val endValue: String = StateAttributes.END_VALUE_PREFIX + name
    val endValueType: String = StateAttributes.END_VALUE_TYPE_PREFIX + name
    val stale: String = StateAttributes.STALE_PREFIX + name
}
