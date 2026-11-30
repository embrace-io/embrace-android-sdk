package io.embrace.android.embracesdk.internal.worker

/**
 * Key used to obtain a shared [BackgroundWorker] or [io.embrace.android.embracesdk.internal.worker.PriorityWorker] instance.
 */
sealed class Worker(val threadName: String) {

    /**
     * Workers that execute tasks by sorting them by priority.
     */
    sealed class Priority(threadName: String) : Worker(threadName) {

        /**
         * Saves/loads request information from files cached on disk.
         */
        object DataPersistenceWorker : Priority("data-persistence")
    }

    /**
     * Workers that execute tasks on a background thread using FIFO.
     */
    sealed class Background(threadName: String) : Worker(threadName) {

        /**
         * Used to perform miscellaneous tasks that don't involve I/O & don't require guarantees about
         * running on a specific thread or in a specific order.
         */
        object NonIoRegWorker : Background("non-io-reg")

        /**
         * Used to perform miscellaneous tasks that _do_ involve I/O & don't require guarantees about
         * running on a specific thread or in a specific order.
         */
        object IoRegWorker : Background("io-reg")

        /**
         * Used for periodic writing of session/background activity payloads to disk.
         */
        object PeriodicCacheWorker : Background("periodic-cache")

        /**
         * Used for writing session telemetry to the session-part directory.
         */
        object SessionPersistenceWorker : Background("session-persistence")

        /**
         * Dedicated to delivering app state events to log receivers registered by the app. Their callbacks may be slow, and
         * nothing else in the SDK should wait behind them.
         */
        object StateEventWorker : Background("state-events")

        /**
         * Monitor thread that checks the main thread for thread blockages
         */
        object ThreadBlockageWatchdogWorker : Background("thread-blockage-watchdog")

        /**
         * Worker used to handle payload scheduling
         */
        object DeliverySchedulingWorker : Background("delivery-scheduling")

        /**
         * Worker that performs blocking HTTP requests against the Embrace API: payload upload and
         * remote config fetch. Network work belongs here rather than on a worker shared with
         * latency-sensitive registration tasks such as [IoRegWorker].
         */
        object HttpRequestWorker : Background("http-request")
    }
}
