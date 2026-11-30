package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber

/**
 * Takes the events that tell an app's own log receivers about app state.
 */
interface StateEventSink {

    /**
     * Emits one event describing [change]. [after] holds all values once the change is applied, and [previous] is the
     * outgoing value, null for a state's initial one.
     */
    fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot)

    /**
     * Emits the event that gives every state's value as a session part that started at [startTimeMs] opens.
     */
    fun emitSnapshot(startTimeMs: Long, snapshot: StateSnapshot)
}

/**
 * Turns app state changes into event-named log records destined only for app-registered log receivers. A marker in the
 * emit context prevents these records from entering the Embrace payload.
 */
class StateEventLogger(
    private val loggerProvider: () -> Logger,
    private val rootContextProvider: () -> Context,
    private val processIdentifier: String,

    /**
     * When set, each change event inlines the full set of values resulting from it.
     */
    private val verbose: Boolean,

    /**
     * Reads the SDK clock, in milliseconds since the epoch.
     */
    private val nowMs: () -> Long,
) : StateEventSink {

    override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot) {
        emit(StateAttributes.CHANGE_EVENT_NAME, change.timeMs) {
            // the change's own attributes go first, so that none of them can replace one written below
            for ((key, value) in change.attributes) {
                setStringAttribute(key, value)
            }
            setCommonAttributes(change.sequence)
            setStringAttribute(StateAttributes.NAME, change.name)
            setStringAttribute(StateAttributes.NEW_VALUE, change.value.text)
            if (change.value.generated) {
                setStringAttribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.SYSTEM_VALUE_TYPE)
            }
            if (previous != null) {
                setStringAttribute(StateAttributes.PREVIOUS_VALUE, previous.text)
                if (previous.generated) {
                    setStringAttribute(StateAttributes.PREVIOUS_VALUE_TYPE, StateAttributes.SYSTEM_VALUE_TYPE)
                }
            }
            if (verbose) {
                setValues(after)
            }
        }
    }

    override fun emitSnapshot(startTimeMs: Long, snapshot: StateSnapshot) {
        emit(StateAttributes.SNAPSHOT_EVENT_NAME, startTimeMs) {
            setCommonAttributes(snapshot.sequence)
            setValues(snapshot)
        }
    }

    private fun emit(eventName: String, timeMs: Long, attributes: AttributesMutator.() -> Unit) {
        loggerProvider().emit(
            body = null,
            eventName = eventName,
            timestamp = timeMs.millisToNanos(),
            observedTimestamp = nowMs().millisToNanos(),
            context = rootContextProvider().forStateEvent(),
            severityNumber = SeverityNumber.INFO,
            severityText = INFO_TEXT,
        ) {
            attributes()
        }
    }

    private fun AttributesMutator.setCommonAttributes(sequence: Long) {
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateAttributes.SEQ, sequence)
        setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.PROCESS_ENTITY_TYPE)
        setStringAttribute(StateAttributes.ENTITY_ID, processIdentifier)
    }

    private fun AttributesMutator.setValues(snapshot: StateSnapshot) {
        for (i in 0 until snapshot.size) {
            val keys = snapshot.keysAt(i)
            val value = snapshot.valueAt(i)
            setStringAttribute(keys.value, value.text)
            if (value.generated) {
                setStringAttribute(keys.valueType, StateAttributes.SYSTEM_VALUE_TYPE)
            }
        }
    }

    private companion object {
        const val INFO_TEXT = "INFO"
    }
}
