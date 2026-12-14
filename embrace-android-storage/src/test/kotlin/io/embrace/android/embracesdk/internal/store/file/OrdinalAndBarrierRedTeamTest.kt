package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.store.Ordinal
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Belongs at:
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/store/file/OrdinalAndBarrierRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-storage:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.store.file.OrdinalAndBarrierRedTeamTest"
 */
internal class OrdinalAndBarrierRedTeamTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var file: File
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        file = File(tempFolder.root, "ordinals.bin")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    /**
     * Finding 13 (C1 / A2-8): A seed returning -1 encodes as 0 (the UNSET sentinel), so the slot stays UNSET and
     * subsequent calls re-invoke seed() instead of incrementing to 0. In production, SessionOrchestratorImpl seeds
     * Ordinal.SessionPart from currentUserSession()?.userSessionNumber?.toInt(), which is -1 if UserSession failed.
     */
    @Test
    fun `seed returning -1 should advance on the next increment rather than remaining unset`() {
        MmapOrdinalStore.create(FileSystem.SYSTEM, file.toOkioPath(), emptyMap())
        val store = checkNotNull(MmapOrdinalStore.open(file, errorHandler))

        assertEquals(-1, store.incrementAndGet(Ordinal.SessionPart) { -1 })
        assertEquals(0, store.incrementAndGet(Ordinal.SessionPart) { -1 })
    }

    /**
     * C1 / A2-14: A file truncated inside the 4-byte header (2 bytes) is treated as bad magic and reset;
     * a file cut off mid-slot (6 bytes: valid magic + 2 high bytes of slot 0) is zero-padded on growth,
     * turning the truncated slot bytes into a corrupted high integer instead of resetting or failing.
     */
    @Test
    fun `file truncated inside header resets with OrdinalStoreOpenFail and mid-slot truncation is handled`() {
        file.writeBytes(byteArrayOf(0x4F, 0x52)) // partial "OR" magic
        val recovered = MmapOrdinalStore.open(file, errorHandler)
        assertNotNull(recovered)
        assertEquals(1, recovered?.incrementAndGet(Ordinal.Crash))
        assertEquals(listOf(SdkErrorType.OrdinalStoreOpenFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })

        // 6 bytes: valid "ORDS" magic + 2 bytes of slot 0 (0x00, 0x05)
        file.writeBytes(byteArrayOf(0x4F, 0x52, 0x44, 0x53, 0x00, 0x05))
        val midSlotStore = checkNotNull(MmapOrdinalStore.open(file, errorHandler))
        // After setLength(28), bytes 4..7 become 0x00050000 = 327680 -> decode = 327679 -> next = 327680
        assertEquals(1, midSlotStore.incrementAndGet(Ordinal.Crash))
    }

    /**
     * C1 / A2-23: When several held writes throw during open(), all remaining writes still run and the first
     * failure is rethrown.
     */
    @Test
    fun `write barrier runs all writes and rethrows the first failure when several throw`() {
        val ran = mutableListOf<String>()
        val barrier = WriteBarrier()
        barrier.runWhenOpen { throw IllegalArgumentException("first") }
        barrier.runWhenOpen { throw IllegalStateException("second") }
        barrier.runWhenOpen { ran.add("third") }

        val thrown = assertThrows(IllegalArgumentException::class.java) { barrier.open() }
        assertEquals("first", thrown.message)
        assertEquals(listOf("third"), ran)
    }

    /**
     * Finding 14 (C1 / A2-24): WriteBarrier.open() clears `held = null` before running the held writes outside the
     * lock, so a concurrent runWhenOpen() call runs its write BEFORE an earlier held write finishes, violating
     * request-order execution.
     */
    @Test
    fun `concurrent runWhenOpen during open runs after earlier held writes`() {
        val barrier = WriteBarrier()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val firstStarted = CountDownLatch(1)
        val allowFirstToFinish = CountDownLatch(1)

        barrier.runWhenOpen {
            firstStarted.countDown()
            allowFirstToFinish.await(5, TimeUnit.SECONDS)
            order.add("held-1")
        }

        val opener = thread { barrier.open() }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        val lateWriter = thread {
            barrier.runWhenOpen { order.add("late-2") }
        }
        Thread.sleep(50)
        allowFirstToFinish.countDown()

        opener.join(5_000)
        lateWriter.join(5_000)
        assertEquals(listOf("held-1", "late-2"), order)
    }
}
