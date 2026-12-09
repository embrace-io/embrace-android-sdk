package io.embrace.android.embracesdk.internal.storage

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import okio.FileSystem
import okio.Path
import java.io.File

/**
 * Resolves each [SdkDir] to a directory the SDK can write to.
 */
interface SdkStorage {

    /**
     * The file system that every directory returned by [dir] belongs to.
     */
    val fileSystem: FileSystem

    /**
     * The directory that holds every [SdkDir].
     */
    val root: Path

    /**
     * Returns the directory for [dir].
     */
    fun dir(dir: SdkDir): Path

    /**
     * Returns where [dir] is without creating it.
     */
    fun path(dir: SdkDir): Path

    /**
     * Synchronously deletes all persisted telemetry.
     */
    fun deleteTelemetry()
}

/**
 * Creates [SdkStorageImpl] under [noBackupFilesDir]. Nothing is created until a dir is first requested, so this does
 * no disk I/O.
 */
fun createSdkStorage(fileSystem: FileSystem, noBackupFilesDir: Path, errorHandler: ErrorHandler): SdkStorageImpl =
    SdkStorageImpl(fileSystem, noBackupFilesDir / SdkStorageLayout.ROOT_DIR_NAME, errorHandler)

/**
 * Returns [dir] as a [File], resolved on first access.
 */
fun SdkStorage.lazyFile(dir: SdkDir): Lazy<File> = lazy { dir(dir).toFile() }

/**
 * Whether this directory is, or is in, [SdkDir.Telemetry].
 */
internal val SdkDir.isTelemetry: Boolean
    get() = generateSequence(this, SdkDir::parent).any { it == SdkDir.Telemetry }
