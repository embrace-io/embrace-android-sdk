package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateEventEmitter
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber

private const val SEVERITY_TEXT = "INFO"

/**
 * [StateEventEmitter] backed by the OpenTelemetry logger. Records are emitted with [LogMark.appReceiversOnly] set and
 * have no body.
 */
class LogStateEventEmitter(
    private val loggerProvider: () -> Logger,
    private val processIdentifierProvider: () -> String,
    private val nowNanos: () -> Long,
) : StateEventEmitter {

    override fun emitChange(change: StateJournalRecord.Change, previous: StateValue?, after: StateSnapshot?) {
        emit(StateKeys.CHANGE_EVENT, change.timestampMs.millisToNanos()) {
            // set first, so that where one shares a key with what follows, the SDK's own value is the one kept
            for (attribute in change.attributes) {
                setStringAttribute(attribute.key, attribute.value)
            }
            setCommon(change.sequence)
            setStringAttribute(StateKeys.NAME, change.name)
            setStringAttribute(StateKeys.NEW_VALUE, change.value.text)
            if (change.value.generated) {
                setStringAttribute(StateKeys.NEW_VALUE_TYPE, StateKeys.SYSTEM_VALUE_TYPE)
            }
            if (previous != null) {
                setStringAttribute(StateKeys.PREVIOUS_VALUE, previous.text)
                if (previous.generated) {
                    setStringAttribute(StateKeys.PREVIOUS_VALUE_TYPE, StateKeys.SYSTEM_VALUE_TYPE)
                }
            }
            if (after != null) {
                setValues(after)
            }
        }
    }

    override fun emitSnapshot(open: StateJournalRecord.Open) {
        emit(StateKeys.SNAPSHOT_EVENT, open.partStartMs.millisToNanos()) {
            setCommon(open.sequence)
            setValues(open.snapshot)
        }
    }

    private fun emit(eventName: String, timeNanos: Long, attributes: AttributesMutator.() -> Unit) {
        val observedNanos = nowNanos()
        loggerProvider().emit(
            eventName = eventName,
            timestamp = timeNanos,
            observedTimestamp = observedNanos,
            context = currentContext().withLogMark(LogMark(observedNanos, timeGiven = true, appReceiversOnly = true)),
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT,
            attributes = attributes,
        )
    }

    private fun AttributesMutator.setCommon(sequence: Long) {
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateKeys.SEQUENCE, sequence)
        setStringAttribute(StateKeys.ENTITY_TYPE, StateKeys.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateKeys.ENTITY_ID, processIdentifierProvider())
    }

    private fun AttributesMutator.setValues(snapshot: StateSnapshot) {
        for (index in 0 until snapshot.size) {
            val value = snapshot.valueAt(index)
            setStringAttribute(snapshot.valueKeyAt(index), value.text)
            if (value.generated) {
                setStringAttribute(StateKeys.VALUE_TYPE_PREFIX + snapshot.nameAt(index), StateKeys.SYSTEM_VALUE_TYPE)
            }
        }
    }
}
