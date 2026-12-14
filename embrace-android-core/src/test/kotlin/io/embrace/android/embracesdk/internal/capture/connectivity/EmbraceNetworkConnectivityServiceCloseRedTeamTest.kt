// Target path: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/capture/connectivity/EmbraceNetworkConnectivityServiceCloseRedTeamTest.kt
// Run command: ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.capture.connectivity.EmbraceNetworkConnectivityServiceCloseRedTeamTest"
@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.ContextWrapper
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Test

// Finding 6 (fails at c9e594e9d):
// #5054 moved onReceive onto NonIoRegWorker without checking closed or clearing listeners in close(),
// so broadcasts queued before disable/close still notify listeners after teardown.
internal class EmbraceNetworkConnectivityServiceCloseRedTeamTest {

    @Test
    fun `broadcast queued before close does not notify listeners after close`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val received = mutableListOf<ConnectivityStatus>()
        val service = EmbraceNetworkConnectivityService(
            context = ContextWrapper(null),
            backgroundWorker = BackgroundWorker(executor),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            connectivityAvailable = { true },
            activeNetworkInfo = { fakeConnectedWifi() },
        )
        service.addNetworkConnectivityListener { received += it }
        received.clear() // ignore initial Unverified replay

        // Broadcast arrives and queues check on NonIoRegWorker, then SDK disables and closes the service.
        service.onReceive(ContextWrapper(null), Intent(ConnectivityManager.CONNECTIVITY_ACTION))
        service.close()

        // WorkerThreadPoolImpl.close() executes already-queued immediate tasks.
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<ConnectivityStatus>(), received)
    }

    private fun fakeConnectedWifi(): NetworkInfo {
        val constructor = NetworkInfo::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance(ConnectivityManager.TYPE_WIFI, 0, "WIFI", "").apply {
            val setDetailedState = NetworkInfo::class.java.getDeclaredMethod(
                "setDetailedState",
                NetworkInfo.DetailedState::class.java,
                String::class.java,
                String::class.java,
            )
            setDetailedState.isAccessible = true
            setDetailedState.invoke(this, NetworkInfo.DetailedState.CONNECTED, null, null)
        }
    }
}
