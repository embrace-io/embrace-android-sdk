package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class FilePersistedSdkStateStoreTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val path = "/install_state/persisted_sdk_state.bin".toPath()
    private val executor = BlockingScheduledExecutorService(blockingMode = true)
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private var writes = 0
    private var failWrites = false

    @Before
    fun setUp() {
        fsRule.fileSystem.createDirectories(path.parent!!)
    }

    @Test
    fun `missing file creates and persists identity`() {
        val state = createStore().snapshot()
        assertEquals(PersistedSdkState(deviceId = "device-id", installTimestampMs = 5000L), state)
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)
        assertEquals(state, createStore(uuid = "other").snapshot())
    }

    @Test
    fun `missing file is persisted by a worker that runs inline`() {
        executor.blockingMode = false
        val state = createStore().snapshot()
        assertEquals(1, writes)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
        assertEquals(state, createStore(uuid = "other").snapshot())
    }

    @Test
    fun `updates are coalesced into one write and read back`() {
        val store = createStore()
        store.update { userId = "a" }
        store.update { sessionProperties = mapOf("k" to "v") }
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)

        val reread = createStore(uuid = "other")
        assertEquals(store.snapshot(), reread.snapshot())
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)
    }

    @Test
    fun `corrupt file reads as empty state and is replaced`() {
        fsRule.fileSystem.write(path) { writeUtf8("garbage") }
        val state = createStore().snapshot()
        assertEquals(PersistedSdkState(deviceId = "device-id", installTimestampMs = 5000L), state)
        assertEquals("PersistedSdkStateLoadFail", errorHandler.sdkErrorMessages.single().msg)

        executor.runCurrentlyBlocked()
        assertEquals(1, writes)
        assertEquals(state, createStore(uuid = "other").snapshot())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `a directory at the state path reads as empty state and tracks the load failure`() {
        fsRule.fileSystem.createDirectories(path)
        val store = createStore()
        assertEquals(PersistedSdkState(deviceId = "device-id", installTimestampMs = 5000L), store.snapshot())
        assertEquals("PersistedSdkStateLoadFail", errorHandler.sdkErrorMessages.first().msg)
        executor.runCurrentlyBlocked()
        assertEquals("b", store.update { userId = "b" }.userId)
        executor.runCurrentlyBlocked()
    }

    @Test
    fun `concurrent updates are all in the state a later launch reads`() {
        executor.blockingMode = false
        val store = createStore()
        val start = CountDownLatch(1)
        val threads = List(THREADS) { t ->
            thread {
                start.await(5, TimeUnit.SECONDS)
                repeat(UPDATES) { i ->
                    store.update { sessionProperties = sessionProperties + ("$t-$i" to "v") }
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(10_000) }
        store.flush()

        val expected = (0 until THREADS).flatMap { t -> (0 until UPDATES).map { i -> "$t-$i" } }.toSet()
        assertEquals(expected, store.snapshot().sessionProperties.keys)
        assertEquals(expected, createStore(uuid = "other").snapshot().sessionProperties.keys)
    }

    @Test
    fun `failed write keeps the previous file`() {
        createStore().update { userId = "kept" }
        executor.runCurrentlyBlocked()
        failWrites = true
        createStore().update { userId = "lost" }
        executor.runCurrentlyBlocked()
        failWrites = false

        assertEquals("PersistedSdkStateWriteFail", errorHandler.sdkErrorMessages.single().msg)
        assertEquals("kept", createStore().snapshot().userId)
    }

    @Test
    fun `flush writes a pending update on the calling thread`() {
        val store = createStore()
        store.update { userId = "flushed" }
        store.flush()
        assertEquals(1, writes)
        assertEquals("flushed", createStore(uuid = "other").snapshot().userId)

        executor.runCurrentlyBlocked()
        assertEquals(1, writes)
    }

    @Test
    fun `flush without a pending update doesn't write`() {
        val store = createStore()
        store.snapshot()
        executor.runCurrentlyBlocked()
        store.flush()
        assertEquals(1, writes)
    }

    @Test
    fun `created file is read back by a store`() {
        val state = PersistedSdkState(
            deviceId = "created-id",
            installTimestampMs = 1000L,
            userId = "user-id",
            sessionProperties = mapOf("key" to "value"),
            userSession = UserSessionMetadata.Classified(2000L, "session-id", 3L, 4L, 5L, 6, 7000L, true),
            hostedSdkVersion = "1.2.3",
            hostedPlatformVersion = "0.79.0",
            rnBundleUrl = "assets://index.android.bundle",
            rnBundleId = "bundle-id",
            appVersionStartupScope = "2.1.0",
        )
        FilePersistedSdkStateStore.create(fsRule.fileSystem, path, state)

        assertEquals(state, createStore().snapshot())
        executor.runCurrentlyBlocked()
        assertEquals(0, writes)
    }

    @Test
    fun `a seeded store holds its writes until the barrier opens`() {
        FilePersistedSdkStateStore.create(fsRule.fileSystem, path, PersistedSdkState("on-disk", 1L))
        val barrier = WriteBarrier()
        val store = createStore(initial = PersistedSdkState("seeded", 2L), barrier = barrier)
        assertEquals("seeded", store.snapshot().deviceId)
        store.update { userId = "held" }
        store.flush()
        executor.runCurrentlyBlocked()
        assertEquals(0, writes)

        barrier.open()
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)
        assertEquals("held", createStore().snapshot().userId)
    }

    private fun createStore(
        uuid: String = "device-id",
        initial: PersistedSdkState? = null,
        barrier: WriteBarrier = WriteBarrier(open = true),
    ) = FilePersistedSdkStateStore(
        fileSystem = object : ForwardingFileSystem(fsRule.fileSystem) {
            override fun atomicMove(source: Path, target: Path) {
                if (failWrites) throw IOException("rename failed")
                writes++
                super.atomicMove(source, target)
            }
        },
        path = path,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
        clock = FakeClock(currentTime = 5000L),
        uuidSource = { uuid },
        initial = initial,
        writes = barrier,
    )

    private companion object {
        const val THREADS = 4
        const val UPDATES = 50
    }
}
