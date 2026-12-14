package io.embrace.android.embracesdk.internal.envelope.resource

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Red team, C3 install source in the envelope, cases 4, 8, 9, 13 and 18.
 *
 * Belongs at
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/envelope/resource/RedTeamInstallSourceTrackerTest.kt
 *
 * Run: ./gradlew :embrace-android-core:testReleaseUnitTest --tests "*RedTeamInstallSourceTrackerTest*"
 */
internal class RedTeamInstallSourceTrackerTest {

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val executor = BlockingScheduledExecutorService(blockingMode = true)
    private val source = InstallSource("com.android.vending", null, 2)

    /**
     * Case 8: the source is "null until it has been read or if reading it failed". A listener that throws is not a
     * failed read, so the source stays set, and the failure is reported.
     */
    @Test
    fun `a callback that throws keeps the install source and is reported`() {
        val tracker = tracker { source }

        tracker.startAsyncRetrieval { error("listener failed") }
        executor.runCurrentlyBlocked()

        assertEquals(source, tracker.installSource)
        assertEquals(
            SdkErrorType.InstallSourceCaptureFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
    }

    /**
     * Case 9: nothing is reported, and no callback runs, before the worker has read the source.
     */
    @Test
    fun `the install source is absent until the worker reads it`() {
        var retrieved = 0
        val tracker = tracker { source }

        tracker.startAsyncRetrieval { retrieved++ }
        assertNull(tracker.installSource)
        assertEquals(0, retrieved)

        executor.runCurrentlyBlocked()
        assertEquals(source, tracker.installSource)
        assertEquals(1, retrieved)
    }

    /**
     * Case 13: "Call once". A second call must not leave the source absent or stale: the last read wins and each
     * call's callback runs.
     */
    @Test
    fun `a second retrieval reads again and keeps a source`() {
        var reads = 0
        var retrieved = 0
        val tracker = tracker {
            reads++
            source.copy(packageSource = reads)
        }

        tracker.startAsyncRetrieval { retrieved++ }
        tracker.startAsyncRetrieval { retrieved++ }
        executor.runCurrentlyBlocked()

        assertEquals(source.copy(packageSource = 2), tracker.installSource)
        assertEquals(2, retrieved)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    /**
     * Case 4: an empty installer or initiating package name is passed through as read, not turned into null.
     */
    @Test
    fun `empty package names are kept as read`() {
        val empty = InstallSource("", "", null)
        val tracker = tracker { empty }

        tracker.startAsyncRetrieval {}
        executor.runCurrentlyBlocked()

        assertEquals(empty, tracker.installSource)
    }

    private fun tracker(reader: () -> InstallSource) = InstallSourceTracker(
        reader = reader,
        backgroundWorker = BackgroundWorker(executor),
        errorHandler = errorHandler,
    )
}
