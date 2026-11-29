package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.journal.AppendCallback
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.atomic.AtomicInteger

/**
 * One event of the replay, ready to be emitted: when it happened, its event name, and its attributes.
 */
class StateEventRecord(
    val eventName: String,
    val timeMs: Long,
    val observedTimeMs: Long,
    val stringAttributes: List<Pair<String, String>>,
    val seq: Long,
)

/**
 * Emits an event of the replay to the app's own log processors and exporters alone.
 */
fun interface StateEventEmitter {
    fun emit(event: StateEventRecord)
}

/**
 * Emits change and snapshot events to app log processors and exporters. Each event is queued after its journal record is
 * appended, and a dedicated [worker] builds and emits them one by one in sequence order. At most [maxWaiting] events
 * are queued: change events beyond that are dropped, snapshot events never are.
 */
class StateReplay(
    private val worker: BackgroundWorker,
    private val emitter: StateEventEmitter,
    private val verbose: Boolean,
    private val processIdentifier: () -> String,
    private val clock: Clock,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val maxWaiting: Int = MAX_WAITING_EVENTS,
) : StateEventQueue {

    private val waiting = AtomicInteger(0)

    /**
     * How many events wait for their append or for the worker.
     */
    val waitingCount: Int
        get() = waiting.get()

    override fun changeEvent(record: JournalRecord.Change, snapshot: StateSnapshot, previous: JournalValue?): AppendCallback? {
        if (waiting.get() >= maxWaiting) {
            return null
        }
        waiting.incrementAndGet()
        return Pending { buildChange(record, snapshot, previous) }
    }

    override fun snapshotEvent(partStartTimeMs: Long, snapshot: StateSnapshot): AppendCallback {
        waiting.incrementAndGet()
        return Pending { buildSnapshot(partStartTimeMs, snapshot) }
    }

    private inner class Pending(private val build: () -> StateEventRecord) : AppendCallback {

        override fun onAppended() {
            val handedOver = try {
                !worker.submit { emit(build) }.isCancelled
            } catch (ignored: Throwable) {
                false
            }
            if (!handedOver) {
                waiting.decrementAndGet()
                telemetryService.trackAppliedLimit(StateRecorder.EVENT_LEFT_OUT, AppliedLimitType.DROP)
            }
        }

        // the record was not appended, so no event shows the change; the stop is counted as a journal that stopped
        override fun onDropped() {
            waiting.decrementAndGet()
        }
    }

    internal fun emit(build: () -> StateEventRecord) {
        try {
            emitter.emit(build())
        } catch (exc: Throwable) {
            telemetryService.trackAppliedLimit(StateRecorder.EVENT_LEFT_OUT, AppliedLimitType.DROP)
            errorHandler.trackSdkError(SdkErrorType.StateEventEmitFail, exc)
        } finally {
            waiting.decrementAndGet()
        }
    }

    private fun buildChange(record: JournalRecord.Change, snapshot: StateSnapshot, previous: JournalValue?): StateEventRecord {
        val attrs = ArrayList<Pair<String, String>>()
        // custom attributes go first so the SDK's attributes below take precedence
        record.attributes.forEach { attrs.add(it.key to it.value) }
        attrs.add(EmbType.State.key to EmbType.State.value)
        attrs.add(AppStateKeys.NAME to record.name)
        attrs.add(AppStateKeys.NEW_VALUE to record.value)
        if (record.generated) {
            attrs.add(AppStateKeys.NEW_VALUE_TYPE to AppStateKeys.SYSTEM)
        }
        if (previous != null) {
            attrs.add(AppStateKeys.PREVIOUS_VALUE to previous.value)
            if (previous.generated) {
                attrs.add(AppStateKeys.PREVIOUS_VALUE_TYPE to AppStateKeys.SYSTEM)
            }
        }
        if (verbose) {
            snapshot.writeValues(start = true) { key, value -> attrs.add(key to value) }
        }
        addEntity(attrs)
        return StateEventRecord(AppStateKeys.CHANGE_EVENT, record.timeMs, clock.now(), attrs, record.seq)
    }

    private fun buildSnapshot(partStartTimeMs: Long, snapshot: StateSnapshot): StateEventRecord {
        val attrs = ArrayList<Pair<String, String>>()
        attrs.add(EmbType.State.key to EmbType.State.value)
        snapshot.writeValues(start = true) { key, value -> attrs.add(key to value) }
        addEntity(attrs)
        return StateEventRecord(AppStateKeys.SNAPSHOT_EVENT, partStartTimeMs, clock.now(), attrs, snapshot.seq)
    }

    private fun addEntity(attrs: MutableList<Pair<String, String>>) {
        attrs.add(AppStateKeys.ENTITY_TYPE to AppStateKeys.ENTITY_PROCESS)
        attrs.add(AppStateKeys.ENTITY_ID to processIdentifier())
    }

    companion object {
        const val MAX_WAITING_EVENTS: Int = 1000
    }
}
