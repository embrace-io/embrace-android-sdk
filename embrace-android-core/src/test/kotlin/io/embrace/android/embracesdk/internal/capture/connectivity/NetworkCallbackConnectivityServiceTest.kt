package io.embrace.android.embracesdk.internal.capture.connectivity

import android.net.ConnectivityManager
import android.net.FakeConnectivityManager
import android.net.FakeNetwork
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class NetworkCallbackConnectivityServiceTest {

    private lateinit var service: NetworkCallbackConnectivityService
    private lateinit var connectivityManager: FakeConnectivityManager
    private lateinit var lazyConnectivityManager: Lazy<ConnectivityManager?>
    private lateinit var receivedConnectivityStatuses: MutableList<ConnectivityStatus>
    private val networkConnectivityListener =
        NetworkConnectivityListener { status -> receivedConnectivityStatuses.add(status) }

    @Before
    fun setUp() {
        connectivityManager = FakeConnectivityManager()
        receivedConnectivityStatuses = mutableListOf()
        lazyConnectivityManager = lazy { connectivityManager }
        service = createService(fakeBackgroundWorker(), lazyConnectivityManager)
    }

    @Test
    fun `connectivity manager is not obtained when service is constructed`() {
        val lazyManager = lazy { connectivityManager }
        createService(fakeBackgroundWorker(), lazyManager)
        assertFalse(lazyManager.isInitialized())
    }

    @Test
    fun `connectivity manager is obtained on the background worker rather than the calling thread`() {
        val executor = BlockingScheduledExecutorService()
        val lazyManager = lazy { connectivityManager }
        createService(BackgroundWorker(executor), lazyManager).register()

        assertFalse(lazyManager.isInitialized())
        executor.runCurrentlyBlocked()
        assertTrue(lazyManager.isInitialized())
    }

    @Test
    fun `register calls registerDefaultNetworkCallback with service as callback`() {
        service.register()
        assertTrue(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `adding listener before registration`() {
        service.addNetworkConnectivityListener(networkConnectivityListener)
        service.register()
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.single())
    }

    @Test
    fun `adding listener after registration`() {
        service.register()
        service.addNetworkConnectivityListener(networkConnectivityListener)
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.single())
    }

    @Test
    fun `register called twice only registers once`() {
        service.register()
        service.register()
        service.addNetworkConnectivityListener(networkConnectivityListener)
        assertEquals(1, connectivityManager.networkCallbacks.size)
    }

    @Test
    fun `exception during register is caught and does not propagate`() {
        createService(fakeBackgroundWorker(), lazyOf<ConnectivityManager?>(null)).register()
    }

    @Test
    fun `onAvailable makes doesn't change connectivity status but onCapabilitiesChanged does`() {
        initService()
        val newNetwork = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.onAvailable(newNetwork)
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.single())
        service.onCapabilitiesChanged(newNetwork, TestNetwork.ConnectedWifi.capabilities)
        assertEquals(2, receivedConnectivityStatuses.size)
        assertEquals(TestNetwork.ConnectedWifi.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `switching from a connected to a disconnected network of the same type will update listener`() {
        initWithNetwork(TestNetwork.ConnectedWifi)
        assertEquals(TestNetwork.ConnectedWifi.status, receivedConnectivityStatuses.single())
        val newerNetwork = setActiveNetwork(TestNetwork.DisconnectedWifi)
        service.onAvailable(newerNetwork)
        service.onCapabilitiesChanged(newerNetwork, TestNetwork.DisconnectedWifi.capabilities)
        assertEquals(2, receivedConnectivityStatuses.size)
        assertEquals(TestNetwork.DisconnectedWifi.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `switching to all the connections`() {
        initService()
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.last())
        TestNetwork.entries.forEach { testNetwork ->
            setActiveNetwork(testNetwork).let { network ->
                service.onAvailable(network)
                service.onCapabilitiesChanged(network, testNetwork.capabilities)
            }
            assertEquals(testNetwork.status, receivedConnectivityStatuses.last())
        }
    }

    @Test
    fun `switching from unverified to connected unknown will result in a dispatch`() {
        initService()
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.last())
        setActiveNetwork(TestNetwork.ConnectedUnknown).let { network ->
            service.onAvailable(network)
            service.onCapabilitiesChanged(network, TestNetwork.ConnectedUnknown.capabilities)
        }
        assertEquals(2, receivedConnectivityStatuses.size)
        assertEquals(TestNetwork.ConnectedUnknown.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `onCapabilitiesChanged for non-current network does not dispatch`() {
        val originalNetwork = initWithNetwork(TestNetwork.ConnectedWifi)
        service.onAvailable(originalNetwork)
        assertNotEquals(originalNetwork, setActiveNetwork(TestNetwork.ConnectedWan))
        service.onCapabilitiesChanged(originalNetwork, TestNetwork.ConnectedWifi.capabilities)
        assertEquals(TestNetwork.ConnectedWifi.status, receivedConnectivityStatuses.single())
    }

    @Test
    fun `onLost for current network will switch connectivity status to none`() {
        val network = initWithNetwork(TestNetwork.ConnectedWifi)
        service.onLost(network)
        assertEquals(2, receivedConnectivityStatuses.size)
        assertEquals(TestNetwork.None.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `onLost for current network make subsequent capability changes for that network not be processed`() {
        initWithNetwork(TestNetwork.ConnectedWifi)
        val newNetwork = setActiveNetwork(TestNetwork.ConnectedWan)
        service.onAvailable(newNetwork)
        service.onLost(newNetwork)
        service.onCapabilitiesChanged(newNetwork, TestNetwork.ConnectedWan.capabilities)
        assertEquals(TestNetwork.None.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `onLost for non-current network is ignored`() {
        val oldNetwork = initWithNetwork(TestNetwork.ConnectedWifi)
        val newNetwork = setActiveNetwork(TestNetwork.ConnectedWan)
        service.onAvailable(newNetwork)
        service.onLost(oldNetwork)
        assertEquals(TestNetwork.ConnectedWifi.status, receivedConnectivityStatuses.last())
        service.onCapabilitiesChanged(newNetwork, TestNetwork.ConnectedWan.capabilities)
        assertEquals(TestNetwork.ConnectedWan.status, receivedConnectivityStatuses.last())
    }

    @Test
    fun `switching to the same or different networks with equivalent connectivity status will not result in multiple dispatches`() {
        initWithNetwork(TestNetwork.ConnectedWifi)
        val newWifi = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.onAvailable(newWifi)
        service.onCapabilitiesChanged(newWifi, TestNetwork.ConnectedWifi.capabilities)
        service.onCapabilitiesChanged(newWifi, TestNetwork.ConnectedWifi.capabilities)
        assertEquals(1, receivedConnectivityStatuses.size)
    }

    @Test
    fun `addNetworkConnectivityListener gets current status upon addition`() {
        val newNetwork = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.register()
        service.onAvailable(newNetwork)
        service.onCapabilitiesChanged(newNetwork, TestNetwork.ConnectedWifi.capabilities)
        service.addNetworkConnectivityListener(networkConnectivityListener)
        assertEquals(TestNetwork.ConnectedWifi.status, receivedConnectivityStatuses.single())
    }

    @Test
    fun `removeNetworkConnectivityListener stops updates`() {
        initService()
        service.removeNetworkConnectivityListener(networkConnectivityListener)
        val newNetwork = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.onAvailable(newNetwork)
        service.onCapabilitiesChanged(newNetwork, TestNetwork.ConnectedWifi.capabilities)
        assertEquals(ConnectivityStatus.Unverified, receivedConnectivityStatuses.single())
    }

    @Test
    fun `close calls unregisterNetworkCallback with service as callback`() {
        service.register()
        assertTrue(connectivityManager.networkCallbacks.contains(service))
        service.close()
        assertFalse(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `close without register is a no-op`() {
        service.close()
        assertFalse(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `register after close is a no-op`() {
        service.register()
        service.close()
        service.register()
        assertFalse(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `close before queued register runs prevents registration`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val service = createService(BackgroundWorker(executor), lazyConnectivityManager)
        service.register()
        service.close()
        executor.runCurrentlyBlocked()
        assertFalse(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `close called twice does not throw`() {
        service.register()
        service.close()
        service.close()
        assertFalse(connectivityManager.networkCallbacks.contains(service))
    }

    @Test
    fun `callbacks after close do not notify listeners`() {
        val network = initWithNetwork(TestNetwork.ConnectedWifi)
        service.close()
        service.onCapabilitiesChanged(network, TestNetwork.DisconnectedWifi.capabilities)
        service.onLost(network)
        assertEquals(listOf(TestNetwork.ConnectedWifi.status), receivedConnectivityStatuses)
    }

    @Test
    fun `listener added after close is not notified`() {
        val network = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.register()
        service.close()
        service.addNetworkConnectivityListener(networkConnectivityListener)
        service.onCapabilitiesChanged(network, TestNetwork.DisconnectedWifi.capabilities)
        assertEquals(emptyList<ConnectivityStatus>(), receivedConnectivityStatuses)
    }

    @Test
    fun `a listener that closes the service stops later listeners hearing the status`() {
        val network = setActiveNetwork(TestNetwork.ConnectedWifi)
        service.register()
        service.addNetworkConnectivityListener { status ->
            if (status == TestNetwork.DisconnectedWifi.status) {
                service.close()
            }
        }
        service.addNetworkConnectivityListener(networkConnectivityListener)
        service.onCapabilitiesChanged(network, TestNetwork.DisconnectedWifi.capabilities)
        assertEquals(listOf(TestNetwork.ConnectedWifi.status), receivedConnectivityStatuses)
    }

    @Test
    fun `close does not wait for a listener that is running`() {
        // the listener's immediate status when it is added
        assertCloseDoesNotWait(blockOn = { true }) { service, listener ->
            service.addNetworkConnectivityListener(listener)
        }
        // the first status, which register() reads from the active network
        assertCloseDoesNotWait(blockOn = { it == TestNetwork.ConnectedWifi.status }) { service, listener ->
            setActiveNetwork(TestNetwork.ConnectedWifi)
            service.addNetworkConnectivityListener(listener)
            service.register()
        }
        // a status change from a callback
        assertCloseDoesNotWait(blockOn = { it == TestNetwork.DisconnectedWifi.status }) { service, listener ->
            val network = setActiveNetwork(TestNetwork.ConnectedWifi)
            service.register()
            service.addNetworkConnectivityListener(listener)
            service.onCapabilitiesChanged(network, TestNetwork.DisconnectedWifi.capabilities)
        }
    }

    @Test
    fun `listener added before registration hears the active network's status even when registering fails`() {
        listOf(null, SecurityException("denied")).forEach { failure ->
            val manager = FakeConnectivityManager().apply { registerFailure = failure }
            val network = FakeNetwork()
            manager.active = network
            manager.capabilities[network] = TestNetwork.ConnectedWifi.capabilities
            val observed = mutableListOf<ConnectivityStatus>()
            createService(fakeBackgroundWorker(), lazyOf(manager), FakeErrorHandler(throwOnSdkError = false)).run {
                addNetworkConnectivityListener { observed.add(it) }
                register()
            }
            assertEquals(listOf(ConnectivityStatus.Unverified, TestNetwork.ConnectedWifi.status), observed)
        }
    }

    /**
     * Runs [deliver] on another thread with a listener that blocks once it hears a status [blockOn] accepts, and
     * asserts that closing the service meanwhile returns without waiting for it.
     */
    private fun assertCloseDoesNotWait(
        blockOn: (ConnectivityStatus) -> Boolean,
        deliver: (NetworkCallbackConnectivityService, NetworkConnectivityListener) -> Unit,
    ) {
        val service = createService(fakeBackgroundWorker(), lazyConnectivityManager)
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

    private fun createService(
        backgroundWorker: BackgroundWorker,
        connectivityManager: Lazy<ConnectivityManager?>,
        errorHandler: FakeErrorHandler = FakeErrorHandler(),
    ) = NetworkCallbackConnectivityService(
        backgroundWorker,
        errorHandler,
        connectivityManager,
    ) { caps ->
        val network = TestNetwork.entries.single { it.capabilities === caps }
        connectivityStatus(network.capabilityIds::contains, network.transportIds::contains)
    }

    private fun initWithNetwork(network: TestNetwork): Network {
        val newNetwork = setActiveNetwork(network)
        initService()
        return newNetwork
    }

    private fun initService() {
        service.register()
        service.addNetworkConnectivityListener(networkConnectivityListener)
    }

    private fun setActiveNetwork(testNetwork: TestNetwork): Network {
        val network = FakeNetwork()
        connectivityManager.active = network
        connectivityManager.capabilities[network] = testNetwork.capabilities
        return network
    }

    private enum class TestNetwork(
        val capabilityIds: Set<Int>,
        val transportIds: Set<Int>,
        val status: ConnectivityStatus,
    ) {
        ConnectedWifi(
            setOf(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED),
            setOf(TRANSPORT_WIFI),
            ConnectivityStatus.Wifi(true),
        ),
        DisconnectedWifi(setOf(NET_CAPABILITY_INTERNET), setOf(TRANSPORT_WIFI), ConnectivityStatus.Wifi(false)),
        ConnectedWan(
            setOf(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED),
            setOf(TRANSPORT_CELLULAR),
            ConnectivityStatus.Wan(true),
        ),
        DisconnectedWan(setOf(NET_CAPABILITY_INTERNET), setOf(TRANSPORT_CELLULAR), ConnectivityStatus.Wan(false)),
        ConnectedUnknown(
            setOf(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED),
            emptySet(),
            ConnectivityStatus.Unknown(true),
        ),
        DisconnectedUnknown(setOf(NET_CAPABILITY_INTERNET), emptySet(), ConnectivityStatus.Unknown(false)),
        None(emptySet(), emptySet(), ConnectivityStatus.None),
        ;

        val capabilities = NetworkCapabilities()
    }
}

private const val WAIT_MS = 10_000L
