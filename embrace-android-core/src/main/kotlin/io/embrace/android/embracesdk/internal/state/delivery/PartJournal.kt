package io.embrace.android.embracesdk.internal.state.delivery

import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot

/**
 * What one session part's journal of state changes gave as the part was read for delivery.
 */
class PartJournal(private val outcome: JournalReadOutcome) {

    /** The records of a journal that reads, or null where there is no journal or it cannot be used. */
    val journal: ReadJournal? = (outcome as? JournalReadOutcome.Readable)?.journal

    /** True when a journal file exists but could not be decoded. */
    val unusable: Boolean = outcome is JournalReadOutcome.Unusable

    /** Process identifier from the opening record; null when empty. */
    val processIdentifier: String? = journal?.opening?.processIdentifier?.takeIf { it.isNotEmpty() }

    /**
     * Max sequence number found in any record: opening, listed changes, limit records and the close. 0 for a missing or unreadable
     * journal.
     */
    val highestSeq: Long = journal?.let { read ->
        maxOf(
            read.opening.seq,
            read.changes.lastOrNull()?.seq ?: 0,
            read.limits.maxOfOrNull { it.refusedSeq } ?: 0,
            read.close?.lastSeq ?: 0,
        )
    } ?: 0

    /**
     * Stamp for this part's native crash log, or null when the journal has no values. Values are the latest recorded per state, ordered
     * by the opening then by first appearance in change records. Stale flags go on states hit by their own limit, on all states after
     * the global limit, and on all states when the writer stopped.
     */
    fun deadProcessStamp(): DeadProcessStamp? {
        val read = journal ?: return null
        var snapshot = StateSnapshot.EMPTY
        read.opening.values.forEach { snapshot = snapshot.withValue(highestSeq, it.name, it.value) }
        read.changes.forEach { snapshot = snapshot.withValue(highestSeq, it.name, it.value) }
        if (snapshot.isEmpty) {
            return null
        }
        val listed = (0 until snapshot.size).map(snapshot::nameAt)
        val stale = when {
            read.showsStopped || read.limits.any { it.name == null } -> listed.toSet()
            else -> read.limits.mapNotNullTo(HashSet()) { limit -> limit.name?.takeIf { it in listed } }
        }
        return DeadProcessStamp(snapshot, stale)
    }
}
