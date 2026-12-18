package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.storage.FlushCountingFileSystem
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore.Companion.WRITE_DELAY_MS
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
    private val flushCounting by lazy { FlushCountingFileSystem(fsRule.fileSystem) }
    private var failWrites = false

    @Before
    fun setUp() {
        fsRule.fileSystem.createDirectories(path.parent!!)
    }

    @Test
    fun `missing file creates and persists identity at once`() {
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
    fun `the first write is immediate and later updates within the delay are coalesced and read back`() {
        val store = createStore()
        store.update { userId = "a" }
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)

        store.update { sessionProperties = mapOf("k" to "v") }
        executor.moveForwardAndRunBlocked(WRITE_DELAY_MS / 2)
        store.update { userId = "b" }
        executor.moveForwardAndRunBlocked(WRITE_DELAY_MS / 2 - 1)
        assertEquals(1, writes)
        executor.moveForwardAndRunBlocked(1)
        assertEquals(2, writes)
        assertEquals(store.snapshot(), createStore(uuid = "other").snapshot())
        assertEquals(0, flushCounting.flushes)
    }

    @Test
    fun `write soon writes pending updates without the delay, calls while one is queued share it, and later updates are still coalesced`() {
        val store = createStore()
        store.update { userId = "a" }
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)

        // nothing pending, so nothing to write
        store.writeSoon()
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)

        // written in the background, without waiting for the batch
        store.update { userId = "b" }
        store.writeSoon()
        assertEquals(1, writes)
        executor.runCurrentlyBlocked()
        assertEquals(2, writes)
        assertEquals("b", createStore(uuid = "other").snapshot().userId)

        // the write the update scheduled finds nothing left to write
        executor.moveForwardAndRunBlocked(WRITE_DELAY_MS)
        assertEquals(2, writes)

        store.update { userId = "c" }
        executor.moveForwardAndRunBlocked(WRITE_DELAY_MS - 1)
        assertEquals(2, writes)
        executor.moveForwardAndRunBlocked(1)
        assertEquals(3, writes)
        assertEquals("c", createStore(uuid = "other").snapshot().userId)

        // a call while a soon write is still queued queues nothing more, and the queued write carries both updates
        store.update { userId = "d" }
        store.writeSoon()
        store.update { sessionProperties = mapOf("k" to "d") }
        store.writeSoon()
        assertEquals(1, executor.tasksBlockedCount())
        executor.runCurrentlyBlocked()
        assertEquals(4, writes)
        with(createStore(uuid = "other").snapshot()) {
            assertEquals("d", userId)
            assertEquals(mapOf("k" to "d"), sessionProperties)
        }

        // an update after that write ran is written by the next call
        store.update { userId = "e" }
        store.writeSoon()
        executor.runCurrentlyBlocked()
        assertEquals(5, writes)
        assertEquals("e", createStore(uuid = "other").snapshot().userId)
    }

    @Test
    fun `corrupt file reads as empty state and is replaced`() {
        fsRule.fileSystem.write(path) { writeUtf8("garbage") }
        val state = createStore().snapshot()
        assertEquals(PersistedSdkState(deviceId = "device-id", installTimestampMs = 5000L), state)
        assertEquals("PersistedSdkStateLoadFail", errorHandler.sdkErrorMessages.single().msg)

        runWrites()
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
        runWrites()
        failWrites = true
        createStore().update { userId = "lost" }
        runWrites()
        failWrites = false

        assertEquals("PersistedSdkStateWriteFail", errorHandler.sdkErrorMessages.single().msg)
        assertEquals("kept", createStore().snapshot().userId)
    }

    @Test
    fun `flush writes an update whose background write failed`() {
        val store = createStore()
        store.snapshot()
        executor.runCurrentlyBlocked()

        failWrites = true
        store.update { userId = "retried" }
        runWrites()
        failWrites = false
        assertEquals("PersistedSdkStateWriteFail", errorHandler.sdkErrorMessages.single().msg)

        store.flush()
        assertEquals(2, writes)
        assertEquals("retried", createStore(uuid = "other").snapshot().userId)
    }

    @Test
    fun `flush writes an identity whose first write failed`() {
        failWrites = true
        val store = createStore()
        val state = store.snapshot()
        executor.runCurrentlyBlocked()
        failWrites = false

        store.flush()
        assertEquals(state.deviceId, createStore(uuid = "other").snapshot().deviceId)
    }

    @Test
    fun `an update after a failed write is written in the background`() {
        val store = createStore()
        failWrites = true
        store.update { userId = "failed" }
        executor.runCurrentlyBlocked()
        failWrites = false

        store.update { sessionProperties = mapOf("k" to "v") }
        runWrites()
        assertEquals(1, writes)
        assertEquals(store.snapshot(), createStore(uuid = "other").snapshot())
    }

    @Test
    fun `flush writes a pending update on the calling thread`() {
        val store = createStore()
        store.update { userId = "flushed" }
        store.flush()
        assertEquals(1, writes)
        assertEquals("flushed", createStore(uuid = "other").snapshot().userId)

        runWrites()
        assertEquals(1, writes)
    }

    @Test
    fun `flush without a pending update doesn't write`() {
        val store = createStore()
        store.snapshot()
        runWrites()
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
        runWrites()
        assertEquals(0, writes)
    }

    @Test
    fun `a seeded store holds its writes until the barrier opens`() {
        FilePersistedSdkStateStore.create(fsRule.fileSystem, path, PersistedSdkState("on-disk", 1L))
        val barrier = WriteBarrier()
        val store = createStore(initial = PersistedSdkState("seeded", 2L), barrier = barrier)
        assertEquals("seeded", store.snapshot().deviceId)
        store.update { userId = "held" }
        store.update { sessionProperties = mapOf("k" to "held") }
        store.writeSoon()
        store.flush()
        runWrites()
        assertEquals(0, writes)

        barrier.open()
        runWrites()
        assertEquals(1, writes)
        assertEquals("held", createStore().snapshot().userId)
        assertEquals(mapOf("k" to "held"), createStore().snapshot().sessionProperties)
    }

    private fun runWrites() = executor.moveForwardAndRunBlocked(WRITE_DELAY_MS)

    private fun createStore(
        uuid: String = "device-id",
        initial: PersistedSdkState? = null,
        barrier: WriteBarrier = WriteBarrier(open = true),
    ) = FilePersistedSdkStateStore(
        fileSystem = object : ForwardingFileSystem(flushCounting) {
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
