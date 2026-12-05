package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.isUnderStateStem
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshotReader
import io.embrace.android.embracesdk.internal.utils.Provider
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Computes a log's state attributes and logging-time attribute on the emitting thread.
 *
 * With v2 active, [stateReader] supplies snapshots: each log reads the current one once and gets the packed attribute in Embrace's
 * copy, plus per-state attributes on the record when [plainFormWanted] (the app has its own log processor or exporter). Native crash
 * logs use the dead process's values and exit records get no state. The observed-time attribute is added for caller-timed logs
 * regardless of v2.
 */
internal class LogStamper(
    private val clock: Clock,
    private val stateReader: Provider<StateSnapshotReader?>,
    private val plainFormWanted: Boolean,
) {

    /** Cached packed attribute and sequence for the current snapshot. */
    @Volatile
    private var cached: CachedStamp? = null

    /**
     * Computes the additions and omissions for [log] given [mark]. Returns null when there are none, so the log takes the pre-v2
     * storage path unchanged.
     */
    fun stamp(log: ReadWriteLogRecord, mark: SdkLogMark?): LogStamp? {
        val observedTime = observedTime(log, mark)
        val omitObservedTime = log.attributes.containsKey(LogAttributeKeys.OBSERVED_TIME)
        val reader = stateReader()
        if (reader == null) {
            if (observedTime == null && !omitObservedTime) {
                return null
            }
            return LogStamp(listOfNotNull(observedTime), omitStem = false, omitObservedTime, plainSnapshot = null, staleNames = emptySet())
        }
        val (snapshot, staleNames) = when (mark?.kind) {
            SdkLogMark.Kind.EXIT_RECORD -> StateSnapshot.EMPTY to emptySet()
            SdkLogMark.Kind.NATIVE_CRASH -> mark.deadProcessState?.let {
                it.snapshot to it.staleNames
            } ?: (StateSnapshot.EMPTY to emptySet())
            else -> reader.current() to emptySet()
        }
        val additions = ArrayList<Attribute>(STAMP_ATTRIBUTES + staleNames.size)
        if (!snapshot.isEmpty) {
            additions.addAll(cachedStampOf(snapshot))
            staleNames.forEach { additions.add(Attribute(StateAttributes.STALE_PREFIX + it, true.toString())) }
        }
        observedTime?.let(additions::add)
        val omitStem = log.attributes.keys.any(String::isUnderStateStem)
        val plain = if (plainFormWanted && mark?.kind != SdkLogMark.Kind.EXIT_RECORD) snapshot else null
        return LogStamp(additions, omitStem, omitObservedTime, plain, staleNames)
    }

    private fun observedTime(log: ReadWriteLogRecord, mark: SdkLogMark?): Attribute? {
        val loggedAtMs = when {
            mark != null -> mark.loggedAtMs.takeIf { mark.givenTime }
            (log.timestamp ?: 0) > 0 -> clock.now()
            else -> null
        } ?: return null
        return Attribute(LogAttributeKeys.OBSERVED_TIME, (loggedAtMs * NANOS_PER_MILLI).toString())
    }

    /**
     * Returns cached attributes for [snapshot], rebuilding them when the snapshot changed. Concurrent rebuilds are tolerated.
     */
    private fun cachedStampOf(snapshot: StateSnapshot): List<Attribute> {
        cached?.takeIf { it.snapshot === snapshot }?.let { return it.attributes }
        val attributes = listOf(
            Attribute(StateAttributes.PACKED, snapshot.packed()),
            Attribute(StateAttributes.SEQ, snapshot.seq.toString()),
        )
        cached = CachedStamp(snapshot, attributes)
        return attributes
    }

    private class CachedStamp(val snapshot: StateSnapshot, val attributes: List<Attribute>)

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val STAMP_ATTRIBUTES = 3
    }
}
