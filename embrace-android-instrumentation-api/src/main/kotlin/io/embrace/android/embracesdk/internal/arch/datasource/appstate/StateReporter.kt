package io.embrace.android.embracesdk.internal.arch.datasource.appstate

import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.state.capture.HostedStateReceiver
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * Judges one data source's reports of its state, and the reports a hosted SDK makes into it, and emits each change to the recorder
 * over the event bus.
 *
 * Reading the held value and handing the change to the recorder happen under one lock, so concurrent reports cannot emit an older
 * value after a newer one. The held value is the last one emitted and is what a repeat is compared with, which keeps this class and
 * the recorder in agreement about what counts as a change.
 */
internal class StateReporter<T : Any>(
    private val name: String,
    private val limit: Int,
    private val keys: List<String>,
    private val hostedValue: ((String) -> T?)?,
    private val eventBus: EventBus,
    private val clock: Clock,
    private val processStartTimeMs: Long,
    private val telemetryService: InternalTelemetryService,
    private val outgoingAttributes: (T) -> Map<String, String>,
    private val onValueTaken: (T) -> Unit,
) {

    private val lock = Any()

    // guarded by lock
    private var started = false
    private var declaration: StateDeclaration? = null
    private var current: T? = null
    private var currentText: String = ""
    private var currentGenerated = false
    private var heldDrops = 0

    /**
     * Starts capture with [initial] as the state's first value. A second start does nothing.
     */
    fun start(initial: T) {
        val dropCount = synchronized(lock) {
            if (started) {
                return
            }
            started = true
            judge(initial, initial.toText(), initial.isGenerated(), clock.now(), emptyMap(), 0)
        }
        dropCount?.let(::count)
    }

    /**
     * Judges a report of the data source's own.
     */
    fun report(value: T, timeMs: Long, attributes: Map<String, String>, drops: Int) {
        val dropCount = synchronized(lock) {
            if (!started) {
                StateDropCount.UNDECLARED_UPDATE
            } else {
                judge(value, value.toText(), value.isGenerated(), timeMs, attributes, drops)
            }
        }
        dropCount?.let(::count)
    }

    private fun reportHosted(text: String, timeMs: Long) {
        val convert = hostedValue ?: return
        val dropCount = synchronized(lock) {
            val value = if (text.isEmpty()) null else convert(text)
            if (value == null) {
                StateDropCount.HOSTED_VALUE
            } else {
                // a hosted value is the app's, never one the SDK made up
                judge(value, value.toText(), false, timeMs, emptyMap(), 0)
            }
        }
        dropCount?.let(::count)
    }

    /**
     * Returns what to count after the lock is released, if anything.
     */
    private fun judge(
        value: T,
        text: String,
        generated: Boolean,
        timeMs: Long,
        attributes: Map<String, String>,
        drops: Int,
    ): StateDropCount? {
        if (text.isEmpty()) {
            deliverDrops(drops)
            return StateDropCount.HOSTED_VALUE
        }
        if (timeMs < processStartTimeMs || timeMs > clock.now()) {
            deliverDrops(drops)
            return StateDropCount.CHANGE_TIME
        }
        val declared = declaration ?: declare()
        val allDrops = drops.saturatingAdd(heldDrops)
        heldDrops = 0
        val held = current
        if (held != null && text == currentText && generated == currentGenerated) {
            if (allDrops > 0) {
                emit(StateUpdate(declared, text, generated, timeMs, emptyMap(), allDrops))
            }
            return null
        }
        // gathering resets what the data source accrued for the value being left, so it happens only for a change
        val gathered = held?.let(outgoingAttributes) ?: emptyMap()
        val carried = when {
            // a first value leaves no value behind, so it carries nothing, however late the state was declared
            held == null || allDrops > 0 -> emptyMap()
            gathered.isEmpty() -> attributes
            else -> gathered + attributes
        }
        current = value
        currentText = text
        currentGenerated = generated
        onValueTaken(value)
        emit(StateUpdate(declared, text, generated, timeMs, carried, allDrops))
        return null
    }

    /**
     * Sends the drops a refused report carries, or holds them for the state's first value when it has none yet.
     */
    private fun deliverDrops(drops: Int) {
        if (drops <= 0) {
            return
        }
        val declared = declaration
        if (current == null || declared == null) {
            heldDrops = heldDrops.saturatingAdd(drops)
            return
        }
        emit(StateUpdate(declared, currentText, currentGenerated, clock.now(), emptyMap(), drops))
    }

    private fun declare(): StateDeclaration {
        val receiver = hostedValue?.let { HostedStateReceiver(::reportHosted) }
        return StateDeclaration(name, limit, keys, receiver).also {
            declaration = it
            eventBus.emit(StateDeclaration.KEY, it)
        }
    }

    private fun emit(update: StateUpdate) {
        eventBus.emit(StateUpdate.KEY, update)
    }

    private fun count(dropCount: StateDropCount) {
        telemetryService.trackAppliedLimit(dropCount.telemetryName, AppliedLimitType.DROP)
    }

    private fun T.toText(): String = StateText.cutValue(toString())

    private fun T.isGenerated(): Boolean = this is SystemStateValue

    private fun Int.saturatingAdd(amount: Int): Int {
        val sum = toLong() + amount
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }
}
