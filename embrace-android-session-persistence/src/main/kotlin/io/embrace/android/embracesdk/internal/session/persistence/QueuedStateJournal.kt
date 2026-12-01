package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The journal of one session part as the recorder sees it: records are queued in the order they are offered, and one worker
 * appends them to the file. Offering never touches the file and never waits for it.
 *
 * Every record offered is settled exactly once, as written or as dropped, which is what lets something else wait for a
 * record to reach the file.
 */
class QueuedStateJournal(
    private val worker: BackgroundWorker,
    private val writerProvider: () -> StateJournalWriter?,
    private val onStopped: (QueuedStateJournal) -> Unit = {},
) : StateJournal {

    private val queue = ConcurrentLinkedQueue<StateJournalRecord>()
    private val scheduled = AtomicBoolean()
    private val stopClaimed = AtomicBoolean()
    private var writer: StateJournalWriter? = null
    private var opened = false

    @Volatile
    private var refusing = false

    override fun offer(record: StateJournalRecord): Boolean {
        if (refusing) {
            record.resolve(false)
            return false
        }
        queue.add(record)
        if (scheduled.compareAndSet(false, true) && !submit()) {
            // nothing will run to take what is still queued, so it can never reach the file. A drain that was finishing may
            // have taken this record first: it has then settled the record, and lowered the flag only after doing so
            refusing = true
            discardQueued()
            return false
        }
        return true
    }

    override fun claimStop(): Boolean = stopClaimed.compareAndSet(false, true)

    /**
     * Releases the file. Called on the worker once nothing more can be written for the part.
     */
    fun release() {
        writer?.close()
    }

    private fun submit(): Boolean = try {
        !worker.submit(::drain).isCancelled
    } catch (_: Throwable) {
        false
    }

    private fun drain() {
        while (true) {
            var record = queue.poll()
            while (record != null) {
                write(record)
                record = queue.poll()
            }
            scheduled.set(false)

            // a record offered after the last poll found the flag still raised, so it has nothing scheduled for it
            if (queue.isEmpty() || !scheduled.compareAndSet(false, true)) {
                return
            }
        }
    }

    private fun write(record: StateJournalRecord) {
        val written = try {
            !refusing && target()?.append(record) == true
        } catch (_: Throwable) {
            false
        }
        record.resolve(written)
        if (!written && !refusing) {
            refusing = true
            try {
                onStopped(this)
            } catch (_: Throwable) {
                // the journal is stopped whether or not anything could be told
            }
        }
    }

    private fun target(): StateJournalWriter? {
        if (!opened) {
            opened = true
            writer = writerProvider()
        }
        return writer
    }

    private fun discardQueued() {
        while (true) {
            val record = queue.poll() ?: return
            record.resolve(false)
        }
    }
}
