@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package io.embrace.android.embracesdk.internal.capture.connectivity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkInfo
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class EmbraceNetworkConnectivityServiceTest {

    private lateinit var service: EmbraceNetworkConnectivityService
    private lateinit var testListener: NetworkConnectivityListener
    private var status: ConnectivityStatus? = null
    private lateinit var context: ReceiverRecordingContext
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var worker: BackgroundWorker
    private var networkInfo: () -> NetworkInfo? = { null }

    @Before
    fun setup() {
        context = ReceiverRecordingContext()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        worker = fakeBackgroundWorker()
        service = createService()

        testListener = NetworkConnectivityListener { status -> this@EmbraceNetworkConnectivityServiceTest.status = status }
        service.addNetworkConnectivityListener(testListener)
    }

    /**
     * Asserts that a network connectivity broadcast receiver can be registered/unregistered
     */
    @Test
    @Throws(InterruptedException::class)
    fun `test connectivity broadcast receiver can register and unregister`() {
        service.register()
        assertEquals(listOf(service), context.registered)
        service.close()
        assertEquals(listOf(service), context.unregistered)
    }

    @Test
    fun `receiver is registered as not exported from API 33`() {
        createService(versionAtLeast = true).register()
        assertEquals(Context.RECEIVER_NOT_EXPORTED, context.flags.single())
    }

    @Test
    fun `receiver is registered without flags below API 33`() {
        createService(versionAtLeast = false).register()
        assertNull(context.flags.single())
    }

    @Test
    fun `registration failure from API 33 is tracked`() {
        val failure = SecurityException("denied")
        context.registerFailure = failure
        createService(versionAtLeast = true).register()
        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.ConnectivityUpdateFailure.toString(), error.msg)
        assertEquals(failure, error.throwable)
    }

    @Test
    fun `calling register twice registers only once`() {
        service.register()
        service.register()
        assertEquals(listOf(service), context.registered)
    }

    @Test
    fun `below API 33 the first status comes from the sticky broadcast`() {
        assertEquals(OptimisticWifi, statusAfterStickyReplay(versionAtLeast = false))
    }

    @Test
    fun `on Android 14 and later the first status comes from the sticky broadcast`() {
        context.replayStickyToNotExported = true
        assertEquals(OptimisticWifi, statusAfterStickyReplay(versionAtLeast = true))
    }

    @Test
    fun `test listener get notified when connectivity status changes to WIFI`() {
        // call onReceive to emulate a connectivity status change
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        assertEquals(OptimisticWifi, status)
    }

    @Test
    fun `test listener get notified when connectivity status changes to MOBILE`() {
        // call onReceive to emulate a connectivity status change
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_MOBILE) }
        service.onReceive(context, Intent())
        assertEquals(OptimisticWan, status)
    }

    @Test
    fun `test listener get notified when connectivity status changes to no connectivity`() {
        // call onReceive to emulate a connectivity status change
        networkInfo = { fakeNetworkInfo(false, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        assertEquals(ConnectivityStatus.None, status)
    }

    @Test
    fun `test listener get notified when connectivity status changes and no info obtained`() {
        // call onReceive to emulate a connectivity status change
        networkInfo = { throw IllegalStateException() }
        service.onReceive(context, Intent())
        assertEquals(OptimisticUnknown, status)
    }

    @Test
    fun `test listener get notified when connectivity status changes and not notified when removed`() {
        // call onReceive to emulate a connectivity status change
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_MOBILE) }
        service.onReceive(context, Intent())

        assertEquals(OptimisticWan, status)

        // remove listener and call onReceive again
        service.removeNetworkConnectivityListener(testListener)
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())

        assertEquals(OptimisticWan, status)
    }

    @Test
    fun `network is assumed available when connectivity manager is unavailable`() {
        var observed: ConnectivityStatus? = null
        createService(connectivityAvailable = false).apply {
            addNetworkConnectivityListener { observed = it }
            assertEquals(ConnectivityStatus.Unverified, observed)
            assertTrue(checkNotNull(observed).isConnected)

            // a broadcast must not downgrade the status to None
            onReceive(context, Intent())
            assertEquals(ConnectivityStatus.Unverified, observed)
        }
    }

    @Test
    fun `close without register does not unregister the receiver`() {
        val service = createService()
        service.close()
        assertEquals(emptyList<BroadcastReceiver>(), context.unregistered)
    }

    @Test
    fun `close before queued register runs prevents registration`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val service = EmbraceNetworkConnectivityService(
            context,
            BackgroundWorker(executor),
            errorHandler,
            { true },
            { networkInfo() },
        )
        service.register()
        service.close()
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<BroadcastReceiver>(), context.registered)
        assertEquals(emptyList<BroadcastReceiver>(), context.unregistered)
    }

    @Test
    fun `broadcast is handled on the worker and identical broadcasts notify once`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val service = createService(worker = BackgroundWorker(executor))
        val observed = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { observed.add(it) }
        observed.clear()

        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        service.onReceive(context, Intent())
        assertEquals(emptyList<ConnectivityStatus>(), observed)

        executor.runCurrentlyBlocked()
        assertEquals(listOf(OptimisticWifi), observed)
    }

    @Test
    fun `broadcast queued before close does not notify listeners`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val service = createService(worker = BackgroundWorker(executor))
        val observed = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { observed.add(it) }
        observed.clear()

        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        service.close()
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<ConnectivityStatus>(), observed)
    }

    @Test
    fun `listener added after close is not notified`() {
        service.register()
        service.close()
        val observed = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { observed.add(it) }
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        assertEquals(emptyList<ConnectivityStatus>(), observed)
    }

    @Test
    fun `a listener that closes the service stops later listeners hearing the status`() {
        val service = createService()
        val observed = mutableListOf<ConnectivityStatus>()
        service.addNetworkConnectivityListener { status ->
            if (status == OptimisticWifi) {
                service.close()
            }
        }
        service.addNetworkConnectivityListener { observed.add(it) }
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        service.onReceive(context, Intent())
        assertEquals(listOf(ConnectivityStatus.Unverified), observed)
    }

    @Test
    fun `close does not wait for a listener that is running`() {
        // the listener's immediate status when it is added
        assertCloseDoesNotWait(blockOn = { true }) { service, listener ->
            service.addNetworkConnectivityListener(listener)
        }
        // a status change from a broadcast
        assertCloseDoesNotWait(blockOn = { it == OptimisticWifi }) { service, listener ->
            service.addNetworkConnectivityListener(listener)
            networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
            service.onReceive(context, Intent())
        }
    }

    @Test
    fun `connectivity is not read when service is constructed`() {
        var read = false
        EmbraceNetworkConnectivityService(
            context,
            worker,
            errorHandler,
            { true.also { read = true } },
            { networkInfo().also { read = true } },
        )
        assertFalse(read)
    }

    private fun createService(
        connectivityAvailable: Boolean = true,
        versionAtLeast: Boolean = false,
        worker: BackgroundWorker = this.worker,
    ) =
        EmbraceNetworkConnectivityService(
            context,
            worker,
            errorHandler,
            { connectivityAvailable },
            { networkInfo() },
            { versionAtLeast },
        )

    /**
     * Runs [deliver] on another thread with a listener that blocks once it hears a status [blockOn] accepts, and
     * asserts that closing the service meanwhile returns without waiting for it.
     */
    private fun assertCloseDoesNotWait(
        blockOn: (ConnectivityStatus) -> Boolean,
        deliver: (EmbraceNetworkConnectivityService, NetworkConnectivityListener) -> Unit,
    ) {
        val service = createService()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val listener = NetworkConnectivityListener { status ->
            if (blockOn(status)) {
                entered.countDown()
                release.await()
            }
        }
        val delivery = thread { deliver(service, listener) }
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val closing = thread { service.close() }
            closing.join(WAIT_MS)
            assertFalse(closing.isAlive)
        } finally {
            release.countDown()
            delivery.join()
        }
    }

    private fun statusAfterStickyReplay(versionAtLeast: Boolean): ConnectivityStatus? {
        context.replaySticky = true
        networkInfo = { fakeNetworkInfo(true, ConnectivityManager.TYPE_WIFI) }
        val service = createService(versionAtLeast = versionAtLeast)
        service.register()
        var observed: ConnectivityStatus? = null
        service.addNetworkConnectivityListener { observed = it }
        return observed
    }

    private fun fakeNetworkInfo(connected: Boolean, type: Int): NetworkInfo = object : NetworkInfo(type, 0, null, null) {
        override fun isConnected(): Boolean = connected
        override fun getType(): Int = type
    }

    private class ReceiverRecordingContext : ContextWrapper(null) {
        val registered = mutableListOf<BroadcastReceiver?>()
        val unregistered = mutableListOf<BroadcastReceiver?>()
        val flags = mutableListOf<Int?>()
        var registerFailure: RuntimeException? = null
        var replaySticky = false
        var replayStickyToNotExported = false

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? =
            record(receiver, null)

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? =
            record(receiver, flags)

        private fun record(receiver: BroadcastReceiver?, flags: Int?): Intent? {
            registerFailure?.let { throw it }
            registered.add(receiver)
            this.flags.add(flags)
            val notExported = flags != null && flags and Context.RECEIVER_NOT_EXPORTED != 0
            if (!replaySticky || (notExported && !replayStickyToNotExported)) {
                return null
            }
            return Intent(ConnectivityManager.CONNECTIVITY_ACTION).also { receiver?.onReceive(this, it) }
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            unregistered.add(receiver)
        }
    }
}

private const val WAIT_MS = 10_000L
