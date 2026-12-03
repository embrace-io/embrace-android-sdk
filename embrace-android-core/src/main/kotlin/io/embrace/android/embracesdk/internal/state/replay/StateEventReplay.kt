package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.logs.SdkLogMark
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Emits journaled state changes as event log records for app-registered log receivers, each after its journal record
 * has been written. The Embrace payload carries the same data as a span, so these records are flagged app-only.
 *
 * Calls from the recorder happen inside its lock and only enqueue. Records are built and emitted in sequence order on
 * [worker], which is dedicated to this because app log processors run synchronously inside the emit.
 */
internal class StateEventReplay(
    private val worker: BackgroundWorker,
    private val loggerSupplier: Provider<Logger>,
    private val clock: Clock,
    private val processIdentifier: Provider<String>,
    private val showAllValues: Boolean,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) : StateReplay {

    private val events = ConcurrentLinkedQueue<PendingStateEvent>()
    private val waiting = AtomicInteger(0)
    private val drainRequested = AtomicBoolean(false)
    private val drainTask = Runnable(::drain)
    private val onSettled: () -> Unit = ::requestDrain

    override fun partOpened(partStartTimeMs: Long, snapshot: StateSnapshot): StateRecordSettlement =
        // never left out: it is what gives the values that every later change event is read against
        enqueue(PendingStateEvent(null, snapshot, partStartTimeMs, null, false, onSettled))

    override fun changeListed(
        change: StateJournalRecord.Change,
        after: StateSnapshot,
        previousValue: String?,
        previousGenerated: Boolean,
    ): StateRecordSettlement? {
        if (waiting.get() >= StateLimits.MAX_WAITING_EVENTS) {
            return null
        }
        return enqueue(PendingStateEvent(change, after, change.timestampMs, previousValue, previousGenerated, onSettled))
    }

    private fun enqueue(event: PendingStateEvent): PendingStateEvent {
        waiting.incrementAndGet()
        events.add(event)
        return event
    }

    /**
     * Asks [worker] to emit what can be. If the worker has shut down the events still waiting are lost, as anything not
     * yet emitted is when the process ends.
     */
    private fun requestDrain() {
        if (drainRequested.compareAndSet(false, true)) {
            try {
                worker.submit(drainTask)
            } catch (exc: Throwable) {
                drainRequested.set(false)
            }
        }
    }

    private fun drain() {
        // cleared before the queue is read, so a record settled after the head was looked at asks for another drain
        drainRequested.set(false)
        while (true) {
            // settlement is FIFO, so an unsettled head implies everything after it is unsettled too
            val head = events.peek() ?: return
            val written = head.written ?: return
            events.poll()
            // off the queue before the emit, whose length is up to the app's log processors
            waiting.decrementAndGet()
            if (written) {
                emit(head)
            }
        }
    }

    private fun emit(event: PendingStateEvent) {
        try {
            loggerSupplier().emit(
                eventName = if (event.change == null) StateAttributes.SNAPSHOT_EVENT_NAME else StateAttributes.CHANGE_EVENT_NAME,
                timestamp = event.timeMs.millisToNanos(),
                observedTimestamp = clock.now().millisToNanos(),
                // root context: no parent span; the mark routes the record to app receivers only
                context = SdkLogMark.forAppReceiversOnly().on(rootContext()),
                severityNumber = SeverityNumber.INFO,
                severityText = SEVERITY_TEXT,
            ) {
                writeAttributes(event)
            }
        } catch (exc: Throwable) {
            StateCount.CHANGE_EVENT.countOn(telemetryService)
            errorHandler.trackSdkError(SdkErrorType.StateEventEmitFail, exc)
        }
    }

    private fun AttributesMutator.writeAttributes(event: PendingStateEvent) {
        val change = event.change
        if (change != null) {
            // written first so that SDK-set keys below overwrite any colliding declared key
            for (position in 0 until change.attributes.size - 1 step 2) {
                setStringAttribute(change.attributes[position], change.attributes[position + 1])
            }
        }
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateAttributes.SEQUENCE, change?.sequence ?: event.snapshot.sequence)
        setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateAttributes.ENTITY_ID, processIdentifier())
        if (change != null) {
            setStringAttribute(StateAttributes.NAME, change.name)
            setStringAttribute(StateAttributes.NEW_VALUE, change.value)
            if (change.generated) {
                setStringAttribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM)
            }
            event.previousValue?.let { previous ->
                setStringAttribute(StateAttributes.PREVIOUS_VALUE, previous)
                if (event.previousGenerated) {
                    setStringAttribute(StateAttributes.PREVIOUS_VALUE_TYPE, StateAttributes.VALUE_TYPE_SYSTEM)
                }
            }
        }
        if (change == null || showAllValues) {
            val snapshot = event.snapshot
            for (index in 0 until snapshot.size) {
                val declaration = snapshot.declarationAt(index)
                if (snapshot.isGeneratedAt(index)) {
                    setStringAttribute(declaration.valueTypeKey, StateAttributes.VALUE_TYPE_SYSTEM)
                }
                setStringAttribute(declaration.valueKey, snapshot.valueAt(index))
            }
        }
    }

    private companion object {
        const val SEVERITY_TEXT = "INFO"
    }
}
