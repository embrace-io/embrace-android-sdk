package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.state.HostedStateReportReceiver
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Publishes one state's declaration and updates on the event bus for its data source.
 *
 * It owns the current value and is the single place where change detection happens, so native and hosted reports are
 * compared against the same value with the same rule. Detection and publishing share one lock, so the most recently
 * published update always matches the value held here, even with concurrent reporters.
 *
 * [hostedValue] turns a hosted SDK's text into a value, or is null for a state that takes none. [leavingAttributes]
 * gathers what is known of a value as the state changes away from it. Gathering can reset what it reads, so it is only
 * asked for when the value does change.
 */
internal class StateReporter<T : Any>(
    private val name: String,
    private val changeLimit: Int,
    private val attributeKeys: List<String>,
    private val args: InstrumentationArgs,
    private val hostedValue: ((String) -> T?)?,
    private val leavingAttributes: (T) -> Map<String, String>,
) : HostedStateReportReceiver {

    private val lock = Any()
    private var started = false
    private var declaration: StateDeclaration? = null
    private var held: T? = null
    private var heldText: String? = null
    private var heldGenerated = false

    // drops reported before the state had a value to deliver them with
    private var heldBackDrops = 0

    /**
     * The value last reported that was taken, or null before the state has one.
     */
    val current: T? get() = synchronized(lock) { held }

    /**
     * Declares the state and gives it [firstValue]. Only the first call does anything. A first value with no text is
     * not a value: the state is then declared by the first report that has one.
     */
    fun start(firstValue: T) {
        val count = synchronized(lock) {
            if (started) {
                return
            }
            started = true
            judge(firstValue, args.clock.now(), emptyMap(), 0, hosted = false)
        }
        count?.countOn(args.telemetryService)
    }

    /**
     * Handles a new value [state] effective at [timestampMs], with [attributes] describing the previous value and the
     * number of changes the instrumentation knows it skipped since its last call.
     */
    fun report(state: T, timestampMs: Long, attributes: Map<String, String>, droppedChanges: Int) {
        val count = synchronized(lock) {
            if (started) {
                judge(state, timestampMs, attributes, droppedChanges, hosted = false)
            } else {
                // the state does not exist yet, so this is a report for a state nothing declared
                StateCount.UNDECLARED_UPDATE
            }
        }
        count?.countOn(args.telemetryService)
    }

    override fun onHostedReport(value: String, timestampMs: Long) {
        val state = if (value.isEmpty()) null else hostedValue?.invoke(value)
        val count = if (state == null) {
            StateCount.HOSTED_VALUE
        } else {
            synchronized(lock) {
                if (started) judge(state, timestampMs, emptyMap(), 0, hosted = true) else StateCount.UNDECLARED_UPDATE
            }
        }
        count?.countOn(args.telemetryService)
    }

    /**
     * Emits an update if the report changes the state's value or delivers drops. Returns what to count for a report
     * that is rejected, to be applied after unlocking.
     */
    private fun judge(
        state: T,
        timestampMs: Long,
        attributes: Map<String, String>,
        droppedChanges: Int,
        hosted: Boolean,
    ): StateCount? {
        // truncate before comparing, so values that only differ beyond the limit are equal
        val text = PropertyUtils.truncate(state.toString(), StateLimits.MAX_VALUE_LENGTH)
        val now = args.clock.now()
        val refusal = when {
            text.isEmpty() -> StateCount.HOSTED_VALUE
            timestampMs < args.processStartTimeMs || timestampMs > now -> StateCount.CHANGE_TIME
            else -> null
        }
        if (refusal != null) {
            // the changes were missed whatever is wrong with the report that says so
            deliverDrops(droppedChanges, now)
            return refusal
        }

        // a hosted SDK's value is the app's own, even where its text is one the SDK also generates
        val generated = !hosted && state is SystemStateValue
        val leaving = held
        if (leaving != null && heldText == text && heldGenerated == generated) {
            if (droppedChanges > 0) {
                emit(text, generated, timestampMs, emptyMap(), droppedChanges)
            }
            return null
        }

        val gathered = if (leaving == null) emptyMap() else leavingAttributes(leaving) + attributes
        held = state
        heldText = text
        heldGenerated = generated
        val drops = saturatedSum(droppedChanges.coerceAtLeast(0), heldBackDrops)
        heldBackDrops = 0
        // attributes are discarded when changes were skipped, as they span more than one transition
        emit(text, generated, timestampMs, if (drops > 0) emptyMap() else gathered, drops)
        return null
    }

    private fun deliverDrops(droppedChanges: Int, now: Long) {
        if (droppedChanges <= 0) {
            return
        }
        val text = heldText
        if (text == null) {
            heldBackDrops = saturatedSum(heldBackDrops, droppedChanges)
        } else {
            emit(text, heldGenerated, now, emptyMap(), droppedChanges)
        }
    }

    private fun emit(text: String, generated: Boolean, timestampMs: Long, attributes: Map<String, String>, droppedChanges: Int) {
        val accepted = declaration ?: StateDeclaration(
            name = name,
            changeLimit = changeLimit,
            attributeKeys = attributeKeys,
            hostedReports = this.takeIf { hostedValue != null },
        ).also {
            declaration = it
            args.eventBus.emit(StateDeclaration.KEY, it)
        }
        args.eventBus.emit(StateUpdate.KEY, StateUpdate(accepted, text, generated, timestampMs, attributes, droppedChanges))
    }

    private fun saturatedSum(count: Int, added: Int): Int {
        val sum = count.toLong() + added
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }
}
