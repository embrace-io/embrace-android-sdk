package io.embrace.android.embracesdk.internal.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowStatFs
import java.io.File

@RunWith(AndroidJUnit4::class)
internal class StatFsAvailabilityCheckerTest {

    private val noBackupDir = File("/data/data/com.example/no_backup")
    private val root = File(noBackupDir, "xcor")

    @After
    fun tearDown() {
        ShadowStatFs.reset()
    }

    @Test
    fun `measures the volume at the parent of the dir, or at the dir when it has no parent`() {
        ShadowStatFs.registerStats(noBackupDir, 100, 50, 40)
        ShadowStatFs.registerStats(root, 100, 5, 4)
        assertEquals(40L * ShadowStatFs.BLOCK_SIZE, StatFsAvailabilityChecker(lazy { root }).getAvailableBytes())

        val fileSystemRoot = File("/")
        ShadowStatFs.registerStats(fileSystemRoot, 100, 30, 20)
        assertEquals(20L * ShadowStatFs.BLOCK_SIZE, StatFsAvailabilityChecker(lazy { fileSystemRoot }).getAvailableBytes())
    }
}
