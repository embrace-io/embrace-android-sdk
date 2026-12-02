package io.embrace.android.embracesdk.internal.arch.datasource.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.state.HostedStateReportHandler
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The path of a [io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource] that sends its state to the ordered
 * recorder instead of a span of its own: [declare] emits a [StateDeclaration] and an initial [StateUpdate] on the event bus,
 * and [emit] a [StateUpdate] for each new value.
 *
 * [currentState] and [active] belong to the data source and are shared with it.
 */
internal class RecordedStateReporter<T : Any>(
    private val args: InstrumentationArgs,
    private val stateName: String,
    private val maxTransitions: Int,
    private val changeAttributeKeys: List<String>,
    private val currentState: AtomicReference<T>,
    private val active: AtomicBoolean,
    private val acceptsHostedReports: () -> Boolean,
    private val hostedValue: (text: String) -> T?,
    private val outgoingAttributes: (value: T) -> Map<String, String>,
) {

    // comparing against the emitted value and emitting the update are one step, so callers emit in the order they compared in
    private val lock = Any()

    // guarded by lock
    private var declared = false

    // null until declared, and then for as long as no report has given the state a value
    private var emittedValue: StateValue? = null

    // dropped changes reported while the state had no value to pass them on with; they go out with its first value
    private var heldBackDrops = 0

    // read lazily because acceptsHostedReports belongs to a subclass, which is not constructed yet when this class is
    private val declaration: StateDeclaration by lazy {
        StateDeclaration(
            name = stateName,
            changeLimit = maxTransitions,
            attributeKeys = changeAttributeKeys,
            hostedReports = if (acceptsHostedReports()) HostedStateReportHandler(::onHostedReport) else null,
        )
    }

    /**
     * Emits the declaration and then an update with the current value. Only the first call does anything. If the value's
     * string is empty no update follows the declaration, and the state has no value until a report supplies one.
     */
    fun declare() {
        val firstValueRefused = synchronized(lock) {
            if (declared) {
                return
            }
            declared = true
            active.set(true)
            args.eventBus.emit(StateChannels.DECLARATION, declaration)
            val first = currentState.get().toStateValue()
            if (first.text.isEmpty()) {
                true
            } else {
                emittedValue = first
                args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, first, args.clock.now()))
                false
            }
        }
        if (firstValueRefused) {
            trackRefusal(StateCounts.HOSTED_VALUE)
        }
    }

    /**
     * Emits the report if it is a change, or if it carries a count of changes the instrumentation dropped.
     */
    fun emit(newState: T, timeMs: Long, extraAttributes: Map<String, String>, dropped: Int) {
        val refusal = synchronized(lock) {
            emitOrRefuse(newState, timeMs, extraAttributes, dropped)
        }
        // tracking may take locks of its own
        if (refusal != null) {
            trackRefusal(refusal)
        }
    }

    /**
     * Does the work of [emit] with [lock] held, and returns the name to track a refused report under, or null.
     */
    private fun emitOrRefuse(newState: T, timeMs: Long, extraAttributes: Map<String, String>, dropped: Int): String? {
        if (!declared) {
            return StateCounts.UNDECLARED_UPDATE
        }
        val held = emittedValue
        val value = newState.toStateValue()
        val refusal = when {
            value.text.isEmpty() -> StateCounts.HOSTED_VALUE
            timeMs < args.processStartTimeMs || timeMs > args.clock.now() -> StateCounts.TIME_REFUSED
            else -> null
        }
        if (refusal != null) {
            // neither an empty value nor a bad timestamp says anything about the dropped count, so that part is still passed on
            passOnDrops(held, dropped)
            return refusal
        }

        val changed = value != held
        val drops = withHeldBackDrops(dropped)
        if (!changed && drops <= 0) {
            return null
        }
        var attributes = emptyMap<String, String>()
        if (changed) {
            // always called on a change: the call has the side effect of clearing the tallies for the new value
            val outgoing = outgoingAttributes(currentState.get())
            if (drops <= 0 && held != null) {
                attributes = if (extraAttributes.isEmpty()) outgoing else outgoing + extraAttributes
            }
            currentState.set(newState)
            emittedValue = value
        }
        args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, value, timeMs, attributes, drops))
        return null
    }

    /**
     * Passes on the [dropped] count of a refused report: with a repeat of the value the state holds, or, while it holds none,
     * with its first value when that comes.
     */
    private fun passOnDrops(held: StateValue?, dropped: Int) {
        if (dropped <= 0) {
            return
        }
        if (held != null) {
            args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, held, args.clock.now(), droppedCount = dropped))
        } else {
            heldBackDrops = (heldBackDrops.toLong() + dropped).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    /**
     * Returns [dropped] with any count held back for the state's first value added to it, and holds nothing back any more.
     */
    private fun withHeldBackDrops(dropped: Int): Int {
        val held = heldBackDrops
        if (held == 0) {
            return dropped
        }
        heldBackDrops = 0
        return if (dropped > 0) (held.toLong() + dropped).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else held
    }

    private fun onHostedReport(text: String, timestampMs: Long) {
        val value = if (text.isEmpty()) null else hostedValue(text)
        if (value == null) {
            trackRefusal(StateCounts.HOSTED_VALUE)
        } else {
            emit(value, timestampMs, emptyMap(), 0)
        }
    }

    private fun T.toStateValue(): StateValue = StateValue.of(toString(), this is SystemStateValue)

    private fun trackRefusal(name: String) = args.telemetryService.trackAppliedLimit(name, AppliedLimitType.DROP)
}
