package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

class EmptyDefaultState(initialValue: String) : State<String>(initialValue, NAME) {

    companion object {
        const val NAME: String = "test-empty-default"
    }
}
