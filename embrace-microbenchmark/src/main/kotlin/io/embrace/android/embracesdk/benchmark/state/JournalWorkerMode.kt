package io.embrace.android.embracesdk.benchmark.state

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * Execution mode for the journal worker during a benchmark.
 */
internal enum class JournalWorkerMode {

    /** It never runs: every record waits in its queue. */
    HELD {
        override fun executor(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor().apply {
            // the worker's one thread waits on this for good, so every record handed over queues behind it
            val never = CountDownLatch(1)
            execute { runCatching { never.await() } }
        }
    },

    /** It runs on a thread of its own, free to write whenever it is handed work. */
    IDLE {
        override fun executor(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    },

    /** It runs on the thread that hands it work, so that the write is counted with what handed it over. */
    INLINE {
        override fun executor(): ScheduledExecutorService = InlineScheduledExecutor()
    },
    ;

    abstract fun executor(): ScheduledExecutorService
}
