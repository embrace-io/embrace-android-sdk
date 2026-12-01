package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import java.util.concurrent.TimeUnit

/**
 * Decides what a log record carries of state and of when it was logged, in Embrace's stored copy and on the record an app's
 * own processors and exporters see.
 *
 * @param sdkScopeName the instrumentation scope of the SDK's own logger, to tell its records from an app's
 * @param state present when the second version of state capture runs
 */
class LogStamping(
    private val sdkScopeName: String?,
    private val clock: Clock?,
    private val state: StateOtel?,
) {

    /**
     * What one record gets, worked out once as it is handled.
     */
    class Prepared(
        val snapshot: StateSnapshot?,
        val dead: DeadProcessStamp?,
        val observedNanos: Long?,
        val appStemKeys: List<String>,
        val stripObservedKey: Boolean,
    )

    fun isReplay(context: Context): Boolean = state != null && context.get(StateOtel.REPLAY_KEY) == true

    /**
     * Returns null when the record needs nothing of this, so the caller can take the plain path.
     */
    fun prepare(
        log: ReadWriteLogRecord,
        context: Context,
        skipCurrentProcess: Boolean,
        exitRecord: Boolean,
    ): Prepared? {
        val attributes = log.attributes
        val stripObservedKey = attributes.containsKey(StateAttributes.OBSERVED_TIME)
        val observedNanos = givenTimeObservedNanos(log, context)
        if (state == null) {
            return if (stripObservedKey || observedNanos != null) {
                Prepared(null, null, observedNanos, emptyList(), stripObservedKey)
            } else {
                null
            }
        }
        var stemKeys: MutableList<String>? = null
        for (key in attributes.keys) {
            if (StateAttributes.isUnderStem(key)) {
                (stemKeys ?: ArrayList<String>().also { stemKeys = it }).add(key)
            }
        }
        val dead = if (skipCurrentProcess) context.get(StateOtel.DEAD_STAMP_KEY) else null
        val snapshot = if (skipCurrentProcess || exitRecord) null else state.recorder.current.takeIf { !it.isEmpty }
        return Prepared(snapshot, dead, observedNanos, stemKeys ?: emptyList(), stripObservedKey)
    }

    private fun givenTimeObservedNanos(log: ReadWriteLogRecord, context: Context): Long? {
        context.get(StateOtel.GIVEN_TIME_KEY)?.let { return it }
        if (log.instrumentationScopeInfo.name == sdkScopeName) {
            return null
        }
        val timestamp = log.timestamp ?: return null
        if (timestamp <= 0) {
            return null
        }
        val now = clock?.now() ?: return null
        return TimeUnit.MILLISECONDS.toNanos(now)
    }

    /**
     * Embrace's stored copy: the converted record without values an app set under keys the SDK owns, plus the packed stamp
     * and the time the log was logged.
     */
    fun embraceCopy(base: Log, prepared: Prepared): Log {
        val source = base.attributes.orEmpty()
        val out = ArrayList<Attribute>(source.size + 4)
        source.filterTo(out) { keepInEmbraceCopy(it.key, prepared) }
        prepared.snapshot?.let { snapshot ->
            out.add(Attribute(StateAttributes.PACKED, snapshot.packed))
            out.add(Attribute(StateAttributes.SEQ, snapshot.seq.toString()))
        }
        prepared.dead?.let { dead ->
            out.add(Attribute(StateAttributes.PACKED, dead.packed()))
            out.add(Attribute(StateAttributes.SEQ, dead.seq.toString()))
            dead.stale.forEach { out.add(Attribute(StateAttributes.STALE_PREFIX + it, "true")) }
        }
        prepared.observedNanos?.let { out.add(Attribute(StateAttributes.OBSERVED_TIME, it.toString())) }
        return base.copy(attributes = out)
    }

    private fun keepInEmbraceCopy(key: String?, prepared: Prepared): Boolean = when {
        key == null -> false
        prepared.stripObservedKey && key == StateAttributes.OBSERVED_TIME -> false
        state != null && StateAttributes.isUnderStem(key) -> false
        else -> true
    }

    /**
     * The record an app's processors and exporters see: the per-state attributes, and an empty value in place of any the app
     * set under the state stem that the SDK does not write.
     */
    fun applyToRecord(log: ReadWriteLogRecord, prepared: Prepared) {
        val state = state ?: return
        // only tracked when the app set a key under the stem, so a plain log allocates nothing for it
        val written: HashSet<String>? = if (prepared.appStemKeys.isEmpty()) null else HashSet()
        if (state.plainOnLogs) {
            prepared.snapshot?.let { snapshot ->
                log.setLongAttribute(StateAttributes.SEQ, snapshot.seq)
                written?.add(StateAttributes.SEQ)
                val plain = snapshot.plainAttributes()
                var i = 0
                while (i < plain.size) {
                    log.setStringAttribute(plain[i], plain[i + 1])
                    written?.add(plain[i])
                    i += 2
                }
            }
            prepared.dead?.let { dead ->
                log.setLongAttribute(StateAttributes.SEQ, dead.seq)
                written?.add(StateAttributes.SEQ)
                dead.values.forEach { (name, value) ->
                    val key = StateAttributes.VALUE_PREFIX + name
                    log.setStringAttribute(key, value.text)
                    written?.add(key)
                    if (value.generated) {
                        val typeKey = StateAttributes.VALUE_TYPE_PREFIX + name
                        log.setStringAttribute(typeKey, StateAttributes.SYSTEM)
                        written?.add(typeKey)
                    }
                }
                dead.stale.forEach {
                    val key = StateAttributes.STALE_PREFIX + it
                    log.setBooleanAttribute(key, true)
                    written?.add(key)
                }
            }
        }
        prepared.appStemKeys.forEach { key ->
            if (written?.contains(key) != true) {
                log.setStringAttribute(key, "")
            }
        }
    }
}
