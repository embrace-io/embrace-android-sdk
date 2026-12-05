package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * The file a journal is appended to, held open across the appends made to it.
 */
interface JournalFile : AutoCloseable {

    /** The file's size in bytes. */
    val size: Long

    /** Appends [bytes], returning once the write has reached the file. */
    fun append(bytes: ByteArray)

    /** Truncates the file to [size] bytes. */
    fun truncate(size: Long)
}
