package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * The bytes a journal is kept in. Split out from the writer so that a test can make a write fail part way through.
 */
interface StateJournalStorage : AutoCloseable {

    /**
     * Adds [bytes] to the end. A failure may leave some of them written.
     */
    fun append(bytes: ByteArray)

    /**
     * Cuts everything after the first [size] bytes.
     */
    fun truncate(size: Long)
}
