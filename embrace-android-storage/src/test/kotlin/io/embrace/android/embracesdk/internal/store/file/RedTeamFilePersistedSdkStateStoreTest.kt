package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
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

/**
 * Red team, C1 file-backed stores, cases F1-8, F1-15, F1-16 and F1-20.
 *
 * Belongs at
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/store/file/RedTeamFilePersistedSdkStateStoreTest.kt
 *
 * Run: ./gradlew :embrace-android-storage:testReleaseUnitTest --tests "*RedTeamFilePersistedSdkStateStoreTest*"
 */
internal class RedTeamFilePersistedSdkStateStoreTest {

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

    /**
     * F1-8: "A missing or unreadable file reads as empty state with a new device ID and install timestamp."
     */
    @Test
    fun `a directory where the state file belongs reads as empty state and does not throw`() {
        fsRule.fileSystem.createDirectories(path)
        val store = createStore()
        assertEquals(PersistedSdkState(deviceId = "device-id", installTimestampMs = 5000L), store.snapshot())
        executor.runCurrentlyBlocked()
        assertEquals("b", store.update { userId = "b" }.userId)
        executor.runCurrentlyBlocked()
    }

    /**
     * F1-15 and F1-16: the crash teardown flush is the last chance to write the state. An update whose background
     * write failed is still not on disk, so the flush should write it.
     */
    @Test
    fun `flush writes an update whose background write failed`() {
        val store = createStore()
        store.snapshot()
        executor.runCurrentlyBlocked()
        assertEquals(1, writes)

        failWrites = true
        store.update { userId = "needed after the crash" }
        executor.runCurrentlyBlocked()
        failWrites = false
        assertEquals("PersistedSdkStateWriteFail", errorHandler.sdkErrorMessages.single().msg)

        store.flush()

        assertEquals("needed after the crash", createStore(uuid = "other").snapshot().userId)
    }

    /**
     * F1-15: the identity generated on a first run is written again after a failed write, without waiting for an
     * unrelated update, so that the next launch does not generate another device ID.
     */
    @Test
    fun `identity whose first write failed is persisted by the next flush`() {
        failWrites = true
        val store = createStore()
        val state = store.snapshot()
        executor.runCurrentlyBlocked()
        failWrites = false

        store.flush()

        assertEquals(state.deviceId, createStore(uuid = "other").snapshot().deviceId)
    }

    /**
     * F1-20: updates from several threads, with the worker writing between them and a flush at the end, all land.
     */
    @Test
    fun `concurrent updates are all in the state a later launch reads`() {
        executor.blockingMode = false
        val store = createStore()
        val start = CountDownLatch(1)
        val threads = (0 until THREADS).map { t ->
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

    private fun createStore(uuid: String = "device-id") = FilePersistedSdkStateStore(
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
    )

    private companion object {
        const val THREADS = 4
        const val UPDATES = 50
    }
}
