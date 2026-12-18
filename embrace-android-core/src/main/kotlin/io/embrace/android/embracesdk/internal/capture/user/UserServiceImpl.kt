package io.embrace.android.embracesdk.internal.capture.user

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.store.updateAndWriteSoon
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import java.util.concurrent.CopyOnWriteArraySet

internal class UserServiceImpl(
    private val stateStore: PersistedSdkStateStore,
    private val errorHandler: ErrorHandler,
) : UserService {

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val lock = Any()

    @Volatile
    override var userIdentifier: String? = EmbTrace.trace("load-user-info-from-pref") { stateStore.snapshot().userId }
        set(value) {
            synchronized(lock) {
                if (field == value) {
                    return
                }
                field = value
                stateStore.updateAndWriteSoon { userId = value }
            }
            errorHandler.guardSdkCodeEach(SdkErrorType.UserInfoCallbackFail, listeners) { listener -> listener() }
        }

    override fun addUserIdentifierListener(listener: () -> Unit) {
        listeners.add(listener)
    }
}
