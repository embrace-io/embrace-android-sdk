package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Puts state on a log, in the form each reader takes. Embrace's copy gets every value packed into one attribute, which
 * is O(1) in the number of states. A record that app-registered processors or exporters receive gets one plain
 * attribute for each state, which any backend can filter on, and only where the app has something that receives logs.
 *
 * All of a log's values come from one snapshot, read once with no lock, so they describe a single moment.
 */
internal class LogStateStamp(
    private val source: StateSnapshotSource,
    private val plainForm: Boolean,
) {

    /**
     * The values to stamp a log with: this process's as they are now, or for a log about another process whatever that
     * process recorded, which can be nothing. Null means no state attributes are added, as with an empty snapshot.
     */
    fun snapshotFor(mark: SdkLogMark?): StateSnapshot? {
        val snapshot = if (mark != null && mark.otherProcess) mark.otherProcessState?.snapshot else source.current()
        return snapshot?.takeIf { it.size > 0 }
    }

    /**
     * The states whose stamped value may not have been their last, which only a log about another process can have.
     */
    fun staleNamesFor(mark: SdkLogMark?): List<String> = mark?.otherProcessState?.staleNames.orEmpty()

    /**
     * Adds the packed form to [attributes], which are those of Embrace's copy of a log.
     */
    fun addPacked(attributes: MutableList<Attribute>, snapshot: StateSnapshot, staleNames: List<String>) {
        attributes += Attribute(StateAttributes.SEQUENCE, snapshot.sequence.toString())
        attributes += Attribute(StateAttributes.PACKED, snapshot.packed())
        staleNames.forEach { name ->
            attributes += Attribute(StateAttributes.STALE_PREFIX + name, true.toString())
        }
    }

    /**
     * Writes one attribute per state onto [record] when the app has log receivers. Qualifiers (stale, generated) are
     * written before the value they qualify, so an attribute-count limit cannot drop a qualifier and keep its value.
     */
    fun writePlain(record: ReadWriteLogRecord, snapshot: StateSnapshot, staleNames: List<String>) {
        if (!plainForm) {
            return
        }
        record.setLongAttribute(StateAttributes.SEQUENCE, snapshot.sequence)
        staleNames.forEach { name ->
            record.setBooleanAttribute(StateAttributes.STALE_PREFIX + name, true)
        }
        for (index in 0 until snapshot.size) {
            val declaration = snapshot.declarationAt(index)
            if (snapshot.isGeneratedAt(index)) {
                record.setStringAttribute(declaration.valueTypeKey, StateAttributes.VALUE_TYPE_SYSTEM)
            }
            record.setStringAttribute(declaration.valueKey, snapshot.valueAt(index))
        }
    }
}
