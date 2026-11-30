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
 * the journal can take no more.
 */
class QueuedStateJournalSink(
    private val worker: BackgroundWorker,
    private val writer: StateJournalWriter,
    override val progress: StateJournalProgress,
) : StateJournalSink {

    private val entries = ConcurrentLinkedQueue<Pair<Int, StateJournalRecord>>()
    private val writeQueued = AtomicBoolean(false)

    override fun append(ordinal: Int, record: StateJournalRecord) {
        entries.add(ordinal to record)
        if (writeQueued.compareAndSet(false, true)) {
            val task = try {
                worker.submit(::writeEntries)
            } catch (exc: Throwable) {
                writeQueued.set(false)
                throw exc
            }
            // a worker that has shut down may hand back a task it has already cancelled, and throw nothing
            if (task.isCancelled) {
                writeQueued.set(false)
                throw RejectedExecutionException("The worker takes no more work")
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
