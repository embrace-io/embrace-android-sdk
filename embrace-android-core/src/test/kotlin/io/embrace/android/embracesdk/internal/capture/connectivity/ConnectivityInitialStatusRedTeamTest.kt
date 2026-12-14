@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkInfo
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Red-team test for C14 case 28: what the unflagged registration did that the not-exported one does not.
 *
 * The service never reads the connectivity itself: its first status comes from the sticky CONNECTIVITY_ACTION
 * broadcast that the platform replays to a receiver when it registers. Android 13 does not replay a sticky broadcast
 * to a receiver registered with RECEIVER_NOT_EXPORTED (BroadcastQueue.deliverToRegisteredReceiverLocked skips it with
 * "Exported Denial", because the replayed record has calling uid -1). [StickyReplayContext] models that: it replays
 * the sticky broadcast for the unflagged overload, and for the flagged one only when [replayToNotExported] is set
 * (Android 14 and later).
 *
 * Belongs beside EmbraceNetworkConnectivityServiceTest.
 * Run: ./gradlew :embrace-android-core:testReleaseUnitTest --tests "*ConnectivityInitialStatusRedTeamTest"
 */
internal class ConnectivityInitialStatusRedTeamTest {

    private class StickyReplayContext(private val replayToNotExported: Boolean) : ContextWrapper(null) {
        private val sticky = Intent(ConnectivityManager.CONNECTIVITY_ACTION)

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
            receiver?.onReceive(this, sticky)
            return sticky
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
            if (flags and Context.RECEIVER_NOT_EXPORTED == 0 || replayToNotExported) {
                receiver?.onReceive(this, sticky)
            }
            return sticky
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {}
    }

    private val wifi: NetworkInfo = object : NetworkInfo(ConnectivityManager.TYPE_WIFI, 0, null, null) {
        override fun isConnected(): Boolean = true
        override fun getType(): Int = ConnectivityManager.TYPE_WIFI
    }

    private fun statusAfterRegister(api33OrLater: Boolean, replayToNotExported: Boolean): ConnectivityStatus? {
        val service = EmbraceNetworkConnectivityService(
            StickyReplayContext(replayToNotExported),
            fakeBackgroundWorker(),
            FakeErrorHandler(throwOnSdkError = false),
            { true },
            { wifi },
            { api33OrLater },
        )
        service.register()
        var status: ConnectivityStatus? = null
        service.addNetworkConnectivityListener { status = it }
        return status
    }

    @Test
    fun `below API 33 the first status comes from the sticky broadcast`() {
        assertEquals(OptimisticWifi, statusAfterRegister(api33OrLater = false, replayToNotExported = false))
    }

    @Test
    fun `on Android 14 and later the first status comes from the sticky broadcast`() {
        assertEquals(OptimisticWifi, statusAfterRegister(api33OrLater = true, replayToNotExported = true))
    }

    @Test
    fun `finding - on Android 13 the service knows the connectivity once it has registered`() {
        // fails: the status stays ConnectivityStatus.Unverified until the connectivity next changes
        assertEquals(OptimisticWifi, statusAfterRegister(api33OrLater = true, replayToNotExported = false))
    }
}
