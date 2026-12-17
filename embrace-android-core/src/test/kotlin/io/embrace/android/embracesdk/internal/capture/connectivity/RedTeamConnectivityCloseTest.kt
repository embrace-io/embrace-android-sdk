@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.FakeConnectivityManager
import android.net.FakeNetwork
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkInfo
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class RedTeamConnectivityCloseTest {

    @Test
    fun `NetworkCallbackConnectivityService does not notify listeners when callback fires after close`() {
        val connectivityManager = FakeConnectivityManager()
        val network = FakeNetwork()
        val wifiCaps = NetworkCapabilities()
        connectivityManager.active = network
        connectivityManager.capabilities[network] = wifiCaps

        val service = NetworkCallbackConnectivityService(
            fakeBackgroundWorker(),
            FakeErrorHandler(throwOnSdkError = false),
            lazyOf(connectivityManager),
        ) { caps ->
            if (caps === wifiCaps) {
                connectivityStatus(
                    setOf(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED)::contains,
                    setOf(TRANSPORT_WIFI)::contains,
                )
            } else {
                ConnectivityStatus.None
            }
        }

        val observed = mutableListOf<ConnectivityStatus>()
        service.register()
        service.addNetworkConnectivityListener { observed.add(it) }
        observed.clear()

        service.close()
        service.onLost(network)

        assertTrue(observed.isEmpty())
    }

    @Test
    fun `EmbraceNetworkConnectivityService does not notify a listener added after close`() {
        val context = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? = null
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? = null
            override fun unregisterReceiver(receiver: BroadcastReceiver?) {}
        }
        val service = EmbraceNetworkConnectivityService(
            context = context,
            backgroundWorker = fakeBackgroundWorker(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            connectivityAvailable = { true },
            activeNetworkInfo = { null },
            versionChecker = { false },
        )
        service.register()
        service.close()

        val observed = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { observed.add(it) }
        assertTrue(observed.isEmpty())
    }

    @Test
    fun `EmbraceNetworkConnectivityService notifies remaining listeners if an earlier listener throws`() {
        val context = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? = null
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? = null
            override fun unregisterReceiver(receiver: BroadcastReceiver?) {}
        }
        val wifiInfo = object : NetworkInfo(ConnectivityManager.TYPE_WIFI, 0, null, null) {
            override fun isConnected(): Boolean = true
            override fun getType(): Int = ConnectivityManager.TYPE_WIFI
        }
        val service = EmbraceNetworkConnectivityService(
            context = context,
            backgroundWorker = fakeBackgroundWorker(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            connectivityAvailable = { true },
            activeNetworkInfo = { wifiInfo },
            versionChecker = { false },
        )
        var throwOnUpdate = false
        val secondObserved = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener {
            if (throwOnUpdate) {
                throw IllegalStateException("listener boom")
            }
        }
        service.addNetworkConnectivityListener { secondObserved.add(it) }
        secondObserved.clear()

        throwOnUpdate = true
        service.onReceive(context, Intent(ConnectivityManager.CONNECTIVITY_ACTION))

        assertEquals(listOf(OptimisticWifi), secondObserved)
    }
}
