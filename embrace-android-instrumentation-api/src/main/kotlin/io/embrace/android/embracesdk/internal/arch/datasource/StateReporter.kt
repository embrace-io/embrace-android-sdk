package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.countState
import io.embrace.android.embracesdk.internal.state.cutStateValue
import io.embrace.android.embracesdk.internal.state.declaration.HostedStateReceiver
import io.embrace.android.embracesdk.internal.state.declaration.StateChannels
import io.embrace.android.embracesdk.internal.state.declaration.StateDeclaration
import io.embrace.android.embracesdk.internal.state.declaration.StateUpdate
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * The v2 reporting path of a [StateDataSource]. It registers the state when capture starts, keeps the current value, and compares
 * each report with it under a single lock that also covers the event-bus post, so the recorder's last update always matches what
 * is held here. Only real changes, and repeats that carry instrumentation drops, are posted.
 *
 * Values are truncated before comparison; equality means equal text and equal generated flag. Reports timestamped before process
 * start or in the future are rejected, as is empty text, though any drop count they carry is still forwarded.
 *
 * With [hostedValue] set, hosted SDK reports arrive via the declaration's receiver and go through the same checks; they are never
 * flagged as generated.
 */
internal class StateReporter<T : Any>(
    private val name: String,
    private val changeLimit: Int,
    private val attributeKeys: List<String>,
    private val firstValue: T,
    private val eventBus: EventBus,
    private val clock: Clock,
    private val processStartTimeMs: Long,
    private val telemetryService: InternalTelemetryService,
    private val outgoingAttributes: (T) -> Map<String, String>,
    private val hostedValue: ((String) -> T?)?,
) : HostedStateReceiver {

    private val lock = Any()

    // guarded by lock
    private var started = false
    private var declaration: StateDeclaration? = null
    private var held: StateValue? = null
    private var heldValue: T? = null
    private var heldDrops = 0

    /**
     * Registers the state and records its initial value atomically. An empty initial value defers registration to the first
     * non-empty report. Idempotent.
     */
    fun start() {
        val count = synchronized(lock) {
            if (started) {
                return
            }
            started = true
            val value = valueOf(firstValue)
            if (value.text.isEmpty()) {
                StateCount.HOSTED_VALUE
            } else {
                declare()
                change(firstValue, value, clock.now(), emptyMap(), 0)
                null
            }
        }
        count?.let(telemetryService::countState)
    }

    /**
     * Evaluates a native report of [newValue] at [timeMs]. [attributes] describe the outgoing value; [droppedChanges] counts updates
     * the instrumentation lost since its previous report.
     */
    fun report(newValue: T, timeMs: Long, attributes: Map<String, String>, droppedChanges: Int) {
        val count = synchronized(lock) {
            if (!started) {
                // a report before capture starts is discarded with its drops
                StateCount.UNDECLARED_UPDATE
            } else {
                judge(newValue, valueOf(newValue), timeMs, attributes, droppedChanges)
            }
        }
        count?.let(telemetryService::countState)
    }

    override fun report(text: String, timestampMs: Long) {
        val count = synchronized(lock) {
            val parse = hostedValue
            when {
                parse == null -> StateCount.UNDECLARED_UPDATE
                text.isEmpty() -> StateCount.HOSTED_VALUE
                else -> when (val newValue = parse(text)) {
                    null -> StateCount.HOSTED_VALUE
                    else -> judge(newValue, StateValue(newValue.toString().cutStateValue(), false), timestampMs, emptyMap(), 0)
                }
            }
        }
        count?.let(telemetryService::countState)
    }

    /**
     * Evaluates one report while locked and returns the counts to record after unlocking.
     */
    private fun judge(
        newValue: T,
        value: StateValue,
        timeMs: Long,
        attributes: Map<String, String>,
        drops: Int,
    ): StateCount? {
        if (value.text.isEmpty()) {
            deliverDrops(drops)
            return StateCount.HOSTED_VALUE
        }
        if (timeMs < processStartTimeMs || timeMs > clock.now()) {
            deliverDrops(drops)
            return StateCount.CHANGE_TIME
        }
        if (declaration == null) {
            // registration was deferred by an empty initial value
            declare()
        }
        if (value == held) {
            if (drops > 0) {
                emit(value, timeMs, emptyMap(), drops)
            }
            return null
        }
        change(newValue, value, timeMs, attributes, drops)
        return null
    }

    /**
     * Sets [value] and posts the update. Outgoing attributes describe the previous value; they are omitted when the update also carries
     * drops, and there are none for the initial value.
     */
    private fun change(newValue: T, value: StateValue, timeMs: Long, attributes: Map<String, String>, drops: Int) {
        val leaving = heldValue
        val carried = if (leaving == null) {
            emptyMap()
        } else {
            val gathered = outgoingAttributes(leaving)
            when {
                drops > 0 -> emptyMap()
                attributes.isEmpty() -> gathered
                else -> gathered + attributes
            }
        }
        val totalDrops = plusCapped(drops, heldDrops)
        heldDrops = 0
        held = value
        heldValue = newValue
        emit(value, timeMs, carried, totalDrops)
    }

    /**
     * Passes on drops that a refused report carried: on a repeat of the value held, timed now, or held back until the state's first
     * value where it has none.
     */
    private fun deliverDrops(drops: Int) {
        if (drops <= 0) {
            return
        }
        val value = held
        if (value == null) {
            heldDrops = plusCapped(heldDrops, drops)
        } else {
            emit(value, clock.now(), emptyMap(), drops)
        }
    }

    /**
     * The value this state holds, or null before its first.
     */
    fun currentValue(): T? = synchronized(lock) { heldValue }

    // a count that would pass the largest Int stays there, as the recorder's tallies do
    private fun plusCapped(a: Int, b: Int): Int = (a.toLong() + b).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun declare() {
        val declared = StateDeclaration(name, changeLimit, attributeKeys, if (hostedValue != null) this else null)
        declaration = declared
        eventBus.emit(StateChannels.DECLARATIONS, declared)
    }

    private fun emit(value: StateValue, timeMs: Long, attributes: Map<String, String>, drops: Int) {
        val declared = declaration ?: return
        eventBus.emit(StateChannels.UPDATES, StateUpdate(declared, value, timeMs, attributes, drops))
    }

    private fun valueOf(value: T): StateValue = StateValue(value.toString().cutStateValue(), value is SystemStateValue)
}
