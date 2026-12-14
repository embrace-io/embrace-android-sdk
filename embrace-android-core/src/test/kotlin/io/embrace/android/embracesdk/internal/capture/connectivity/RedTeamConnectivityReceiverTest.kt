package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import org.junit.Assert.assertEquals
import org.junit.Test

internal class RedTeamConnectivityReceiverTest {

    // C14 Case 25: API 33 registerReceiver throwing is tracked as ConnectivityUpdateFailure
    @Test
    fun `API 33 registerReceiver throwing is tracked as ConnectivityUpdateFailure`() {
        val failure = SecurityException("denied")
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val ctx = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
                throw failure
            }
        }
        EmbraceNetworkConnectivityService(
            context = ctx,
            backgroundWorker = fakeBackgroundWorker(),
            errorHandler = errorHandler,
            connectivityAvailable = { true },
            activeNetworkInfo = { null },
            versionChecker = { true },
        ).register()

        assertEquals(SdkErrorType.ConnectivityUpdateFailure.toString(), errorHandler.sdkErrorMessages.single().msg)
        assertEquals(failure, errorHandler.sdkErrorMessages.single().throwable)
    }

    // C14 Case 26: calling register twice registers only once
    @Test
    fun `calling register twice registers only once`() {
        var count = 0
        val ctx = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
                count++
                return null
            }
        }
        val service = EmbraceNetworkConnectivityService(
            context = ctx,
            backgroundWorker = fakeBackgroundWorker(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            connectivityAvailable = { true },
            activeNetworkInfo = { null },
            versionChecker = { true },
        )
        service.register()
        service.register()
        assertEquals(1, count)
    }
}
