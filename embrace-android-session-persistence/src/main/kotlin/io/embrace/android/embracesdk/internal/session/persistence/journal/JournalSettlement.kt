package io.embrace.android.embracesdk.internal.session.persistence.journal

/**
 * Told, once, whether a record handed to a journal was appended to its file or will never be.
 */
fun interface JournalSettlement {
    fun settled(written: Boolean)
}
