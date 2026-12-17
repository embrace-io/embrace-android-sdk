package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The first read of the startup counter on a new app version (when the startup trace is emitted or the first session
 * part ends) resets the counter in ordinals.bin at once and hands the new scope to the persisted SDK state store. The
 * process then dies (native crash, ANR kill, low-memory kill, swipe away) before the state store's delayed write runs.
 */
internal class RedTeamStartupScopeWriteDelayTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Test
    fun `the second launch on a new app version is the second startup when the first died just after reading the counter`() {
        val ordinalsFile = File(tempFolder.root, "ordinals.bin")
        val statePath = File(tempFolder.root, "persisted_sdk_state.bin").toOkioPath()
        MmapOrdinalStore.create(FileSystem.SYSTEM, ordinalsFile.toOkioPath(), emptyMap())
        FilePersistedSdkStateStore.create(
            FileSystem.SYSTEM,
            statePath,
            PersistedSdkState(deviceId = "device-id", installTimestampMs = 1L, appVersionStartupScope = "1.0"),
        )

        // first launch on 2.0: another update is stored first, as the initial transition's user session is, and written at once
        val firstLaunch = BlockingScheduledExecutorService(blockingMode = true)
        val firstState = stateStore(statePath, firstLaunch)
        firstState.update { userId = "user" }
        firstLaunch.runCurrentlyBlocked()
        val firstCount = ScopedOrdinalStore(checkNotNull(MmapOrdinalStore.open(ordinalsFile, errorHandler)), firstState, errorHandler)
            .incrementAndGet(Ordinal.AppVersionStartup, "2.0")
        assertEquals(1, firstCount)
        // every task that is due runs, then the process dies less than WRITE_DELAY_MS later, with no flush
        firstLaunch.runCurrentlyBlocked()

        // second launch on 2.0
        val secondLaunch = BlockingScheduledExecutorService(blockingMode = true)
        val secondState = stateStore(statePath, secondLaunch)
        val secondCount = ScopedOrdinalStore(checkNotNull(MmapOrdinalStore.open(ordinalsFile, errorHandler)), secondState, errorHandler)
            .incrementAndGet(Ordinal.AppVersionStartup, "2.0")

        assertEquals(2, secondCount)
    }

    private fun stateStore(path: okio.Path, executor: BlockingScheduledExecutorService) = FilePersistedSdkStateStore(
        FileSystem.SYSTEM,
        path,
        BackgroundWorker(executor),
        errorHandler,
        FakeClock(currentTime = 5000L),
        { "device-id" },
    )
}
