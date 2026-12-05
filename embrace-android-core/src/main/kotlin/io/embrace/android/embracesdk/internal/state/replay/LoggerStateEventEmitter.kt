package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.logs.SdkLogMark
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.utils.Provider
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.LogAttributes
import java.util.concurrent.TimeUnit

/**
 * Turns replay events into log records on the SDK's shared [logger]. A context mark routes them to app exporters only, so they skip
 * Embrace's copy, session ids and the state stamp.
 *
 * Change records hold the name, new and previous values and the change's attributes, plus all post-change values when [verbose].
 * Snapshot records hold all values. Both are scoped to the process identified by [processIdentifier].
 */
class LoggerStateEventEmitter(
    private val logger: Provider<Logger>,
    private val clock: Clock,
    private val processIdentifier: Provider<String>,
    private val verbose: Boolean,
) : StateEventEmitter {

    override fun emit(event: StateEvent) {
        val loggedAtMs = clock.now()
        val mark =
            SdkLogMark(loggedAtMs = loggedAtMs, givenTime = true, kind = SdkLogMark.Kind.STATE_EVENT, deadProcessState = null)
        logger().emit(
            eventName = when (event) {
                is StateEvent.Change -> StateAttributes.CHANGE_EVENT_NAME
                is StateEvent.Snapshot -> StateAttributes.SNAPSHOT_EVENT_NAME
            },
            timestamp = TimeUnit.MILLISECONDS.toNanos(event.timestampMs),
            observedTimestamp = TimeUnit.MILLISECONDS.toNanos(loggedAtMs),
            context = mark.toContext(),
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT,
        ) {
            when (event) {
                is StateEvent.Change -> writeChange(event)
                is StateEvent.Snapshot -> event.snapshot.forEachPlainAttribute(::setStringAttribute)
            }
            // the SDK's own attributes are written last, so a change's attribute of the same key never replaces one
            setStringAttribute(EmbType.State.key, EmbType.State.value)
            setLongAttribute(StateAttributes.SEQ, event.seq)
            setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.ENTITY_TYPE_PROCESS)
            setStringAttribute(StateAttributes.ENTITY_ID, processIdentifier())
        }
    }

    private fun AttributesMutator.writeChange(change: StateEvent.Change) {
        change.attributes.forEach { (key, value) ->
            // the SDK gives every log its own record id, so a state's attribute of that key stays on the change log alone
            if (key != LogAttributes.LOG_RECORD_UID) {
                setStringAttribute(key, value)
            }
        }
        setStringAttribute(StateAttributes.NAME, change.name)
        writeValue(StateAttributes.NEW_VALUE, StateAttributes.NEW_VALUE_TYPE, change.value)
        change.previous?.let { writeValue(StateAttributes.PREVIOUS_VALUE, StateAttributes.PREVIOUS_VALUE_TYPE, it) }
        if (verbose) {
            change.snapshot.forEachPlainAttribute(::setStringAttribute)
        }
    }

    private fun AttributesMutator.writeValue(valueKey: String, typeKey: String, value: StateValue) {
        setStringAttribute(valueKey, value.text)
        if (value.generated) {
            setStringAttribute(typeKey, StateAttributes.VALUE_TYPE_SYSTEM)
        }
    }

    private companion object {
        const val SEVERITY_TEXT = "INFO"
    }
}
