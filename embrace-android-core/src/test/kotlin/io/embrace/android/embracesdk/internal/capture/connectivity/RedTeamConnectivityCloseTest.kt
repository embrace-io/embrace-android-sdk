@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Test

internal class RedTeamConnectivityCloseTest {

    @Test
    fun `F15 a connectivity broadcast queued before close does not notify listeners after close`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val networkInfo = object : NetworkInfo(ConnectivityManager.TYPE_WIFI, 0, null, null) {
            override fun isConnected(): Boolean = true
            override fun getType(): Int = ConnectivityManager.TYPE_WIFI
        }
        val service = EmbraceNetworkConnectivityService(
            ContextWrapper(null),
            BackgroundWorker(executor),
            FakeErrorHandler(throwOnSdkError = false),
            { true },
            { networkInfo },
        )
        var closed = false
        val notifiedAfterClose = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { status -> if (closed) notifiedAfterClose.add(status) }

        // the broadcast arrives, then the SDK is disabled before the worker gets to it
        service.onReceive(ContextWrapper(null) as Context, Intent())
        closed = true
        service.close()
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<ConnectivityStatus>(), notifiedAfterClose)
    }
}
