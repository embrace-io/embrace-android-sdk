package io.embrace.android.embracesdk.internal.state.journal

import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free settlement ticket for one queued journal record. When the journal worker finishes
 * appending (or drops) the record, it transitions this handle once and notifies any attached
 * listener without requiring either side to take a lock.
 */
class StateJournalRecordHandle {

    private val stateRef = AtomicReference(StateJournalRecordSettlement.PENDING)
    private val listenerRef = AtomicReference<(() -> Unit)?>(null)

    val settlement: StateJournalRecordSettlement
        get() = stateRef.get()

    fun onSettled(listener: () -> Unit) {
        if (stateRef.get() != StateJournalRecordSettlement.PENDING) {
            listener()
            return
        }
        listenerRef.set(listener)
        if (stateRef.get() != StateJournalRecordSettlement.PENDING) {
            listenerRef.getAndSet(null)?.invoke()
        }
    }

    fun markWritten() = settle(StateJournalRecordSettlement.WRITTEN)

    fun markDropped() = settle(StateJournalRecordSettlement.DROPPED)

    private fun settle(outcome: StateJournalRecordSettlement) {
        if (stateRef.compareAndSet(StateJournalRecordSettlement.PENDING, outcome)) {
            listenerRef.getAndSet(null)?.invoke()
        }
    }
}
