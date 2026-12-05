package io.embrace.android.embracesdk.internal.state.model

import io.embrace.android.embracesdk.internal.state.StateAttributes

/**
 * The attribute keys that carry one state's value, built once so that stamping a record concatenates nothing.
 */
class StateKeys(val name: String) {
    val value: String = StateAttributes.VALUE_PREFIX + name
    val valueType: String = StateAttributes.VALUE_TYPE_PREFIX + name
    val endValue: String = StateAttributes.END_VALUE_PREFIX + name
    val endValueType: String = StateAttributes.END_VALUE_TYPE_PREFIX + name
}
