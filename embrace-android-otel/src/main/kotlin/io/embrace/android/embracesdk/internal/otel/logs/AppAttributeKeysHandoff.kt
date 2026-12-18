package io.embrace.android.embracesdk.internal.otel.logs

/**
 * Tells [EmbraceLogRecordProcessor] which attributes of a record the SDK's own logger emits were set by the app, so it
 * can apply the app's limits to those and the SDK's to the rest. OpenTelemetry's context does not carry an extra key
 * through every SDK implementation, and the processor runs on the emitting thread, so the keys are handed over on it.
 */
class AppAttributeKeysHandoff {

    private val keys = ThreadLocal<Set<String>?>()

    /**
     * Runs [emit] with [appKeys] available to the processor on this thread. A record emitted while [emit] runs, such as
     * an SDK error logged on the way, hands over its own keys and leaves these in place for the record that follows.
     */
    fun withKeys(appKeys: Set<String>, emit: () -> Unit) {
        val previous = keys.get()
        keys.set(appKeys)
        try {
            emit()
        } finally {
            if (previous == null) {
                keys.remove()
            } else {
                keys.set(previous)
            }
        }
    }

    /**
     * Takes the keys handed over for the record being processed, so that a record the app's own log processors emit
     * while it is handled, on a logger sharing the SDK's name, is not given them.
     */
    internal fun take(): Set<String>? = keys.get()?.also { keys.remove() }
}
