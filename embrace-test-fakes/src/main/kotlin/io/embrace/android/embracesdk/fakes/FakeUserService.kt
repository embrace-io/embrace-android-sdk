package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.capture.user.UserService

class FakeUserService : UserService {

    var listeners: MutableList<() -> Unit> = mutableListOf()

    override var userIdentifier: String? = null
        set(value) {
            field = value
            listeners.forEach { it() }
        }

    override fun addUserIdentifierListener(listener: () -> Unit) {
        listeners.add(listener)
    }
}
