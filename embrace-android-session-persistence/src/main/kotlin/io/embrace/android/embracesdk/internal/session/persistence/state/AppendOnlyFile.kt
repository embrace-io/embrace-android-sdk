package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * A file that is only appended to, but for being cut back to an earlier length after a write that failed part way.
 */
internal interface AppendOnlyFile : AutoCloseable {

    /** The bytes the file holds, as this writer knows them. */
    val size: Long

    fun append(bytes: ByteArray)

    fun truncate(size: Long)
}
