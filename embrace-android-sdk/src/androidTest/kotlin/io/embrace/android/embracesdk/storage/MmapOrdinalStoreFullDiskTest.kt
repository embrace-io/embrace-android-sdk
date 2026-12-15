package io.embrace.android.embracesdk.storage

import android.content.Context
import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.store.file.MmapOrdinalStore
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

private const val BLOCK_BYTES = 4096L

/**
 * Fills the data partition and checks that the ordinal file failing to grow is an [IOException] the SDK can guard, not
 * a SIGBUS from touching unbacked pages through the mapping, which would kill the process.
 */
@RunWith(AndroidJUnit4::class)
internal class MmapOrdinalStoreFullDiskTest {

    private val dir = File(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir, "full-disk-test")
    private val ordinals = File(dir, "ordinals.bin")
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Before
    fun setUp() {
        dir.deleteRecursively()
        assertTrue(dir.mkdirs())
        assertTrue(ordinals.createNewFile())
        fillDisk(File(dir, "filler"))
        assertTrue(StatFs(dir.path).availableBytes < BLOCK_BYTES)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun createThrowsIoException() {
        assertThrows(IOException::class.java) {
            MmapOrdinalStore.create(FileSystem.SYSTEM, ordinals.toOkioPath(), emptyMap())
        }
    }

    @Test
    fun stageThrowsIoException() {
        assertThrows(IOException::class.java) {
            MmapOrdinalStore.stage(FileSystem.SYSTEM, File(dir, "ordinals.bin.tmp").toOkioPath(), emptyMap(), errorHandler)
        }
    }

    @Test
    fun openTracksTheFailure() {
        assertNull(MmapOrdinalStore.open(ordinals, errorHandler))
        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.OrdinalStoreOpenFail.toString(), error.msg)
        assertTrue(error.throwable is IOException)
    }

    /**
     * Allocates [filler] until the partition has no block left that this app may use. posix_fallocate reserves blocks
     * without writing them, so this takes moments even on a large partition.
     */
    private fun fillDisk(filler: File) {
        RandomAccessFile(filler, "rw").use { raf ->
            var size = 0L
            var chunk = maxOf(StatFs(dir.path).availableBytes, BLOCK_BYTES)
            while (chunk >= BLOCK_BYTES) {
                try {
                    Os.posix_fallocate(raf.fd, size, chunk)
                    size += chunk
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.ENOSPC) {
                        throw e
                    }
                    chunk /= 2
                }
            }
        }
    }
}
