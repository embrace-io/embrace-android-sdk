package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counts what state capture reports to the SDK's own telemetry, safely from any thread.
 */
internal class CountingTelemetryService : InternalTelemetryService {

    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    fun count(name: String): Int = counts[name]?.get() ?: 0

    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
        counts.getOrPut(telemetryType) { AtomicInteger() }.incrementAndGet()
    }

    override fun onPublicApiCalled(name: String) = Unit
    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit
    override fun trackSlowCallback(name: String, durationMs: Long) = Unit
    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}

/**
 * A journal that keeps what it is offered in memory and settles each record as written at once.
 */
internal class RecordingJournal(private val accept: (StateJournalRecord) -> Boolean = { true }) : StateJournal {

    val records = CopyOnWriteArrayList<StateJournalRecord>()
    private val stopClaimed = AtomicBoolean()

    val changes: List<StateJournalRecord.Change>
        get() = records.filterIsInstance<StateJournalRecord.Change>()

    val open: StateJournalRecord.Open
        get() = records.first() as StateJournalRecord.Open

    val close: StateJournalRecord.Close?
        get() = records.lastOrNull() as? StateJournalRecord.Close

    override fun offer(record: StateJournalRecord): Boolean {
        if (!accept(record)) {
            return false
        }
        records.add(record)
        record.resolve(true)
        return true
    }

    override fun claimStop(): Boolean = stopClaimed.compareAndSet(false, true)
}

/**
 * A journal that keeps and settles records as [RecordingJournal] does until one matches [failAfter]. That one is kept and
 * settled as written too, but its hand-over is reported as failed, and nothing is taken after it.
 */
internal class LateFailingJournal(private val failAfter: (StateJournalRecord) -> Boolean) : StateJournal {

    val records = CopyOnWriteArrayList<StateJournalRecord>()
    private val stopClaimed = AtomicBoolean()
    private val stopped = AtomicBoolean()

    override fun offer(record: StateJournalRecord): Boolean {
        if (stopped.get()) {
            record.resolve(false)
            return false
        }
        records.add(record)
        record.resolve(true)
        if (failAfter(record)) {
            stopped.set(true)
            return false
        }
        return true
    }

    override fun claimStop(): Boolean = stopClaimed.compareAndSet(false, true)
}

internal class RecordingReplay : StateReplay {
    val opened = CopyOnWriteArrayList<StateJournalRecord.Open>()
    val changes = CopyOnWriteArrayList<Triple<StateJournalRecord.Change, StateSnapshot, StateValue?>>()

    @Volatile
    var full = false

    override fun onPartOpened(record: StateJournalRecord.Open) {
        opened.add(record)
    }

    override fun onChange(record: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateValue?): Boolean {
        if (full) {
            return false
        }
        changes.add(Triple(record, snapshot, previous))
        return true
    }
}

internal fun StateSnapshot.toMap(): Map<String, StateValue> = (0 until size).associate { nameAt(it) to valueAt(it) }
