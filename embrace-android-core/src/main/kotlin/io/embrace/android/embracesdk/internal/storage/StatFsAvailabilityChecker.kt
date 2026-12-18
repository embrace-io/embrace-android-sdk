package io.embrace.android.embracesdk.internal.storage

import android.os.StatFs
import java.io.File

/**
 * Reports the bytes available on the volume that holds the parent of [dir], or [dir] itself when it has no parent. For
 * the SDK's storage root that parent is `noBackupFilesDir`, on the same volume, which Android creates. The parent is
 * measured because [dir] may not exist, and `StatFs` throws for a path that does not exist.
 */
class StatFsAvailabilityChecker(
    dir: Lazy<File>,
) : StorageAvailabilityChecker {

    private val statFs: StatFs by lazy {
        val file = dir.value
        StatFs((file.parentFile ?: file).path)
    }

    override fun getAvailableBytes(): Long {
        return statFs.availableBytes
    }
}
