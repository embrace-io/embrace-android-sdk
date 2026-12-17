package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fs.FakeFileSystemRule
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A coalesced write that fails once (a transient I/O error) should be retried, as FilePersistedSdkStateStore does
 * by restoring its unwritten flag. With no later change, a store reading the file afterwards should see the change.
 */
internal class RedTeamA7FailedWriteRetryTest {

    @get:Rule
    val fsRule = FakeFileSystemRule()

    private val aeiPath = "/install_state/aei_delivered.bin".toPath()
    private val rulePath = "/install_state/network_capture.bin".toPath()
    private val executor = BlockingScheduledExecutorService(blockingMode = true)
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private var failuresLeft = 0

    @Before
    fun setUp() {
        fsRule.fileSystem.createDirectories(aeiPath.parent!!)
    }

    @Test
    fun `delivered AEI change is on disk after one failed write and no later change`() {
        failuresLeft = 1
        aeiStore().add("lost")
        executor.runCurrentlyBlocked()
        assertEquals("the first write should have failed", 0, failuresLeft)

        // the worker runs again, with no further change
        executor.runCurrentlyBlocked()

        assertEquals(setOf("lost"), aeiStore().ids())
    }

    @Test
    fun `network capture rule decrement is on disk after one failed write and no later change`() {
        failuresLeft = 1
        ruleStore().decrement("a", 5)
        executor.runCurrentlyBlocked()
        assertEquals("the first write should have failed", 0, failuresLeft)

        executor.runCurrentlyBlocked()

        assertEquals(4, ruleStore().remaining("a", 5))
    }

    private fun failingFileSystem() = object : ForwardingFileSystem(fsRule.fileSystem) {
        override fun atomicMove(source: Path, target: Path) {
            if (failuresLeft > 0) {
                failuresLeft--
                throw IOException("transient rename failure")
            }
            super.atomicMove(source, target)
        }
    }

    private fun aeiStore() = FileDeliveredAeiStore(
        fileSystem = failingFileSystem(),
        path = aeiPath,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
    )

    private fun ruleStore() = FileNetworkCaptureRuleStore(
        fileSystem = failingFileSystem(),
        path = rulePath,
        worker = BackgroundWorker(executor),
        errorHandler = errorHandler,
        liveRuleIds = { setOf("a") },
    )
}
