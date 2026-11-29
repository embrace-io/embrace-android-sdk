package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A session part's state journal. [append] only queues the record; the persistence [worker], which also writes the part's other
 * files, appends queued records to the file in order. A burst of records schedules one worker task.
 */
class PartStateJournal(
    private val file: StateJournalFile,
    private val worker: BackgroundWorker,
    private val counter: StateCounter,
    private val onProgress: () -> Unit,
) : StateJournal {

    private val queue = ConcurrentLinkedQueue<JournalTicket>()
    private val scheduled = AtomicBoolean(false)

    @Volatile
    override var stopped: Boolean = false
        private set

    override fun append(record: JournalRecord): JournalTicket {
        val ticket = JournalTicket(record)
        queue.add(ticket)
        if (scheduled.compareAndSet(false, true)) {
            worker.submit {
                scheduled.set(false)
                drain()
            }
        }
        return ticket
    }

    /**
     * Appends every queued record in order. Runs on the persistence worker, so drains never overlap.
     */
    fun drain() {
        var progressed = false
        while (true) {
            val ticket = queue.poll() ?: break
            val appended = !stopped && file.append(ticket.record)
            ticket.outcome = if (appended) JournalTicket.APPENDED else JournalTicket.REFUSED
            progressed = true
            if (!appended && !stopped) {
                stopped = true
                counter.count(StateCount.JOURNAL_STOPPED)
            }
        }
        if (progressed) {
            onProgress()
        }
    }

    /**
     * Appends anything still queued and closes the file. Runs on the persistence worker when the part is sealed.
     */
    fun seal() {
        drain()
        file.close()
    }
}
