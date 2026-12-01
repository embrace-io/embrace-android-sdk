package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * What a log record processor does about state: nothing in a process without the ordered recorder, and with it, attaches the
 * state to a record's payload copy and to the record the app's receivers are given.
 */
internal interface LogStateStamper {

    /**
     * The snapshot to attach to a record carrying [mark], or null if it gets none.
     */
    fun snapshotFor(mark: LogMark?): StateSnapshot?

    /**
     * Whether the app set something under a key that only the SDK may write.
     */
    fun hasReservedKeys(attributes: Map<String, Any>): Boolean

    /**
     * Whether [key] is left off the copy kept for the SDK's payload, which writes it itself.
     */
    fun dropsFromSdkCopy(key: String): Boolean

    /**
     * Replaces whatever state attributes [log] came with by the ones for [snapshot] and [staleNames], for the app's receivers.
     */
    fun stampForApp(log: ReadWriteLogRecord, snapshot: StateSnapshot?, staleNames: List<String>)
}
