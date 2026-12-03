package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * The journal's file as its writer uses it: bytes are added at the end, and the end can be cut back to drop what a
 * failed write left behind. Nothing already in the file is read or rewritten.
 */
interface StateJournalFile : AutoCloseable {

    /**
     * Adds [bytes] at the end. A call that returns has handed the bytes to the operating system, so they outlive this
     * process.
     */
    fun append(bytes: ByteArray)

    /**
     * Drops everything past the first [size] bytes.
     */
    fun truncate(size: Long)
}
