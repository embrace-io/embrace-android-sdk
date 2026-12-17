package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.Path.Companion.toPath
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The persistence worker is shared by the session part writer and the persisted SDK state store. On a JVM crash
 * SessionPartWriterImpl.onCrash drains it with BackgroundWorker.shutdownAndWait(3000) on the crashing thread.
 */
internal class RedTeamStateStoreCrashDrainTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val path = "/install_state/persisted_sdk_state.bin".toPath()

    @Test
    fun `a state update made just before a crash does not hold the crash drain for the write delay`() {
        fsRule.fileSystem.createDirectories(path.parent!!)
        // the executor as WorkerThreadPoolImpl builds it for Worker.Background.PersistenceWorker
        val executor = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val worker = BackgroundWorker(executor)
        val store = FilePersistedSdkStateStore(
            fsRule.fileSystem,
            path,
            worker,
            FakeErrorHandler(throwOnSdkError = false),
            FakeClock(currentTime = 5000L),
            { "device-id" },
        )
        // the first write of a launch, which is not delayed, then wait for the worker to finish it
        store.update { userId = "a" }
        worker.submit(Runnable { }).get(5, TimeUnit.SECONDS)
        // a later update, as a session part transition or a last activity refresh makes
        store.update { userId = "b" }

        // SessionPartWriterImpl.onCrash: worker.shutdownAndWait(CRASH_DRAIN_TIMEOUT_MS)
        val start = System.nanoTime()
        worker.shutdownAndWait(3000)
        val blockedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        assertTrue("the crashing thread waited $blockedMs ms for an idle worker", blockedMs < 500)
    }
}
