package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.store.Ordinal
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Red team, C1 ordinal store, cases A2-7 (stage), A2-8 and A2-14.
 *
 * Belongs at
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/store/file/RedTeamMmapOrdinalStoreTest.kt
 *
 * Run: ./gradlew :embrace-android-storage:testReleaseUnitTest --tests "*RedTeamMmapOrdinalStoreTest*"
 */
class RedTeamMmapOrdinalStoreTest {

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
     * A2-7: stage shares create's rule that USER_SESSION can't be given, and must leave no staged file behind.
     */
    @Test
    fun `stage rejects user session`() {
        val staged = File(tempFolder.root, "ordinals.bin.staged.tmp")
        assertThrows(IllegalArgumentException::class.java) {
            MmapOrdinalStore.stage(FileSystem.SYSTEM, staged.toOkioPath(), mapOf(Ordinal.UserSession to 5), errorHandler)
        }
        assertFalse(staged.exists())
    }

    /**
     * A2-8: OrdinalStore says a never-written ordinal "returns seed() on first read" and increments afterwards. A seed
     * of -1 encodes to the unset marker, so the slot never leaves its seed. The session part ordinal is seeded from
     * the user session number, which is -1 after a failed increment.
     */
    @Test
    fun `an ordinal seeded with -1 increments from its seed`() {
        MmapOrdinalStore.create(FileSystem.SYSTEM, file.toOkioPath(), emptyMap())
        val store = checkNotNull(MmapOrdinalStore.open(file, errorHandler))
        var seeds = 0
        val seed = {
            seeds++
            -1
        }
        assertEquals(-1, store.incrementAndGet(Ordinal.SessionPart, seed = seed))
        assertEquals(0, store.incrementAndGet(Ordinal.SessionPart, seed = seed))
        assertEquals(1, seeds)
    }

    /**
     * A2-8: a counter at its maximum must not wrap to a negative number, which reads as a failed increment or as a
     * count below every earlier one.
     */
    @Test
    fun `a counter at the maximum int does not wrap to a negative value`() {
        MmapOrdinalStore.create(FileSystem.SYSTEM, file.toOkioPath(), mapOf(Ordinal.Session to Int.MAX_VALUE - 1))
        val store = checkNotNull(MmapOrdinalStore.open(file, errorHandler))
        assertEquals(Int.MAX_VALUE, store.incrementAndGet(Ordinal.Session))
        assertTrue(store.incrementAndGet(Ordinal.Session) >= -1)
        assertTrue(checkNotNull(MmapOrdinalStore.open(file, errorHandler)).incrementAndGet(Ordinal.Session) >= -1)
    }

    /**
     * A2-14: a file cut off inside the header, or in the middle of a slot, opens without an error. A file whose magic
     * is intact keeps the slots that are whole.
     */
    @Test
    fun `a file cut off inside the header opens with every ordinal unset`() {
        file.writeBytes(ordinalFile(5, 5, 5, 5, 5, 5).copyOf(2))
        val store = checkNotNull(MmapOrdinalStore.open(file, errorHandler))
        Ordinal.entries.filter { it != Ordinal.UserSession }.forEach {
            assertEquals(1, store.incrementAndGet(it))
        }
        assertEquals(LENGTH, file.length())
    }

    @Test
    fun `a file cut off in the middle of a slot keeps the whole slots before it`() {
        // magic, Crash = 7, NativeCrash = 8, then two of AeiCrash's four bytes
        file.writeBytes(ordinalFile(7, 8, 9, 5, 5, 5).copyOf(4 + 2 * 4 + 2))
        val store = checkNotNull(MmapOrdinalStore.open(file, errorHandler))
        assertEquals(8, store.incrementAndGet(Ordinal.Crash))
        assertEquals(9, store.incrementAndGet(Ordinal.NativeCrash))
        assertEquals(1, store.incrementAndGet(Ordinal.Session))
        assertEquals(1, store.incrementAndGet(Ordinal.SessionPart))
        assertEquals(LENGTH, file.length())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    private companion object {
        const val LENGTH = 4L + 6 * 4
    }
}
