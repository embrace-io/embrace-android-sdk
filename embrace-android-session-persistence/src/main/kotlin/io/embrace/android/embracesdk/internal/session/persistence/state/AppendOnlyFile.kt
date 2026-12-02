package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * Append-only storage that can also truncate back to a known length, to discard a partially written record.
 */
internal interface AppendOnlyFile : AutoCloseable {

    /** The bytes the file holds, as this writer knows them. */
    val size: Long

    fun append(bytes: ByteArray)

    fun truncate(size: Long)
}
