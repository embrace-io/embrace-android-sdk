package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * The file to which one session part's journal is appended.
 */
internal interface StateJournalFile : AutoCloseable {

    /**
     * How many bytes of whole records the file holds.
     */
    val size: Long

    /**
     * Appends [bytes], which survive the process dying once this returns. Throws if they could not all be written.
     */
    fun append(bytes: ByteArray)

    /**
     * Cuts the file back to [size], which removes what a failed append left.
     */
    fun cutBackTo(size: Long)
}
