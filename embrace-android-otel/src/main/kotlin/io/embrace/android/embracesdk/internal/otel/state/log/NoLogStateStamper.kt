package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

internal object NoLogStateStamper : LogStateStamper {

    override fun snapshotFor(mark: LogMark?): StateSnapshot? = null

    override fun hasReservedKeys(attributes: Map<String, Any>): Boolean = false

    override fun dropsFromSdkCopy(key: String): Boolean = false

    override fun stampForApp(log: ReadWriteLogRecord, snapshot: StateSnapshot?, staleNames: List<String>) {
    }
}
