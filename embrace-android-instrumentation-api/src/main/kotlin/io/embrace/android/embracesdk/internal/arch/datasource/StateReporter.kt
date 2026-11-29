package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * Sits inside a state's data source and filters reports so that only real changes reach the recorder. It remembers the
 * current value; a report is a change unless the new value equals it after truncation to the maximum value length and
 * has the same generated flag.
 *
 * The lock is held for the entire report, from reading the held value until the recorder returns, so the last update
 * emitted always matches the held value.
 */
internal class StateReporter<T : Any>(
    private val eventBus: EventBus,
    private val declaration: StateDeclaration,
    private val mode: StateRecordingMode,
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val leavingAttributes: (T) -> Map<String, String>,
) {
    private val lock = Any()

    private var held: T? = null
    private var heldText: String = ""
    private var heldGenerated: Boolean = false

    val current: T?
        get() = synchronized(lock) { held }

    /**
     * Declares the state and gives it its first value, timed now.
     */
    fun start(initial: T) {
        synchronized(lock) {
            eventBus.emit(StateDeclaration.KEY, declaration)
            report(initial, clock.now(), emptyMap(), 0)
        }
    }

    /**
     * Judges one report: refuses it if its time is outside the SDK's clock, passes on a change, and passes on a count of
     * dropped changes even where the value repeats or the time is refused.
     */
    fun report(value: T, timeMs: Long, attributes: Map<String, String>, droppedChanges: Int) {
        synchronized(lock) {
            val text = StateText.cutValue(value.toString())
            val generated = value is SystemStateValue
            val drops = droppedChanges.coerceAtLeast(0)
            val previous = held

            if (timeMs < mode.processStartMs || timeMs > clock.now()) {
                telemetryService.trackAppliedLimit(TIME_REFUSED, AppliedLimitType.DROP)
                if (drops > 0 && previous != null) {
                    emit(heldText, heldGenerated, timeMs, emptyMap(), drops)
                }
                return
            }
            if (previous != null && text == heldText && generated == heldGenerated) {
                if (drops > 0) {
                    emit(heldText, heldGenerated, timeMs, emptyMap(), drops)
                }
                return
            }

            // collecting the outgoing value's attributes resets them, so only do it when there is a change
            val leaving = if (previous != null) leavingAttributes(previous) + attributes else attributes
            held = value
            heldText = text
            heldGenerated = generated
            emit(text, generated, timeMs, if (drops > 0) emptyMap() else leaving, drops)
        }
    }

    private fun emit(text: String, generated: Boolean, timeMs: Long, attributes: Map<String, String>, drops: Int) {
        eventBus.emit(
            StateUpdate.KEY,
            StateUpdate(
                declaration = declaration,
                value = text,
                generated = generated,
                timeMs = timeMs,
                attributes = attributes,
                droppedChanges = drops,
            ),
        )
    }

    private companion object {
        const val TIME_REFUSED = "state_change_time"
    }
}
