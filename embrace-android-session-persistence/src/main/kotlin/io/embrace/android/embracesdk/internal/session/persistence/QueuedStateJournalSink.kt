package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Queues each entry of a state journal for the [worker] that writes session part files, which appends them through [writer] in
 * the order they were handed over. Nothing touches the disk on the thread that hands an entry over.
 *
 * A burst of entries shares one task. If the worker will not take the task, whether it says so by throwing or by handing back
 * a task that is already cancelled, an exception goes back to whatever handed the entry over, which is how that caller learns
 * the journal can take no more. From then on every entry is turned away the same way without being queued.
 *
 * The one exception is the entry that was being handed over when the worker first refused: if a task that was already
 * running has picked it up all the same, it is that task's to write, and it counts as handed over.
 */
class QueuedStateJournalSink(
    private val worker: BackgroundWorker,
    private val writer: StateJournalWriter,
    override val progress: StateJournalProgress,
) : StateJournalSink {

    private val entries = ConcurrentLinkedQueue<Pair<Int, StateJournalRecord>>()
    private val writeQueued = AtomicBoolean(false)

    @Volatile
    private var refused = false

    override fun append(ordinal: Int, record: StateJournalRecord) {
        if (refused) {
            throw RejectedExecutionException("The worker takes no more work")
        }
        val entry = ordinal to record
        entries.add(entry)
        if (writeQueued.compareAndSet(false, true)) {
            val refusal = try {
                // after shutdown, submit can return an already-cancelled task without throwing
                if (worker.submit(::writeEntries).isCancelled) RejectedExecutionException("The worker takes no more work") else null
            } catch (exc: Throwable) {
                exc
            }
            if (refusal != null) {
                writeQueued.set(false)
                refused = true
                // if the entry can no longer be taken back, a write that was already running has picked it up
                if (entries.remove(entry)) {
                    throw refusal
                }
            }
        }
    }

    private fun writeEntries() {
        writeQueued.set(false)
        while (true) {
            val (ordinal, record) = entries.poll() ?: break
            writer.write(ordinal, record)
        }
    }
}
