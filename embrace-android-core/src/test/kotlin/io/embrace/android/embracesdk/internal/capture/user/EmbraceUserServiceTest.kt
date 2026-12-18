package io.embrace.android.embracesdk.internal.capture.user

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

internal class EmbraceUserServiceTest {

    private lateinit var store: FakePersistedSdkStateStore

    @Before
    fun setUp() {
        store = FakePersistedSdkStateStore(
            PersistedSdkState(deviceId = "device-id", installTimestampMs = 0, userId = "f0a923498c"),
        )
    }

    @Test
    fun `user identifier loaded from store`() {
        assertEquals("f0a923498c", createService().userIdentifier)
    }

    @Test
    fun `setting user identifier persists and notifies`() {
        val service = createService()
        var notifications = 0
        service.addUserIdentifierListener { notifications++ }

        service.userIdentifier = "abc"
        assertEquals("abc", service.userIdentifier)
        assertEquals("abc", store.state.userId)
        assertEquals(1, store.writeSoonCount)
        assertEquals(0, store.updatesSinceWriteSoon)

        service.userIdentifier = null
        assertNull(service.userIdentifier)
        assertNull(store.state.userId)
        assertEquals(2, store.writeSoonCount)
        assertEquals(2, notifications)
    }

    @Test
    fun `setting the same user identifier is a no-op`() {
        val service = createService()
        var notifications = 0
        service.addUserIdentifierListener { notifications++ }
        val updateCount = store.updateCount

        service.userIdentifier = "f0a923498c"
        assertEquals(updateCount, store.updateCount)
        assertEquals(0, store.writeSoonCount)
        assertEquals(0, notifications)
    }

    private fun createService() = UserServiceImpl(store, FakeErrorHandler())
}
