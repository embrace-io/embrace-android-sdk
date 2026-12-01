package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.journal.AppendCallback
import io.embrace.android.embracesdk.internal.session.persistence.journal.ClosedState
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalAttribute
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalCount
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.AppStateReader
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Keeps the current value of every declared state and stamps each change with a process-wide sequence number.
 *
 * Callers on any thread go through one monitor, so the sequence, snapshot, window, counters and limits always move
 * together. The critical section is kept cheap: it only counts, copies an array and enqueues work for other threads,
 * so a caller on the main thread never blocks on disk or on application code. Readers use the volatile snapshot and the
 * window without locking.
 */
class StateRecorder(
    private val clock: Clock,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val events: StateEventQueue? = null,
    private val globalLimit: Int = GLOBAL_CHANGE_LIMIT,
    private val windowSize: Int = WINDOW_SIZE,
) : AppStateReader, StateJournals {

    private class Account(val declaration: StateDeclaration, val limit: Int, val keys: Set<String>) {
        var index = -1
        var listedInPart = 0
        var refusedInPart = 0
        var drops = 0
        var ownLimitReached = false
        var lastSeqInPart = 0L
        var notInSession = 0
    }

    private class OpenJournal(val sink: StateJournalSink) {
        var stopped = false
        var stopCounted = false
        var listed = 0
        var refusedTotal = 0
        var globalLimitReached = false
    }

    private class WindowEntry(val snapshot: StateSnapshot, val recordedAtMs: Long)

    /**
     * Tallies of anomalies seen during a call, reported to internal telemetry after the lock is released.
     */
    private class Counts {
        var undeclared = 0
        var refusedDeclaration = 0
        var repeat = 0
        var ownLimit = 0
        var globalLimit = 0
        var eventLeftOut = 0
        var journalStopped = 0
        var overlap = false
    }

    private val lock = Any()

    /** Guarded by [lock]. */
    private val accounts = LinkedHashMap<String, Account>()

    /** Replaced whole, so that a hosted report finds a declaration with no lock. */
    @Volatile
    private var declarations: Map<String, StateDeclaration> = emptyMap()

    /** Guarded by [lock]. */
    private var seq = 0L

    /** Guarded by [lock]. */
    private var journal: OpenJournal? = null

    private val window = AtomicReferenceArray<WindowEntry>(windowSize)

    @Volatile
    private var currentEntry: WindowEntry = WindowEntry(StateSnapshot.EMPTY, Long.MIN_VALUE)

    init {
        window.set(0, currentEntry)
    }

    override fun current(): StateSnapshot = currentEntry.snapshot

    override fun snapshotAt(timeMs: Long): StateSnapshot? {
        val newest = currentEntry
        if (timeMs >= newest.recordedAtMs) {
            return newest.snapshot
        }
        val newestSeq = newest.snapshot.seq
        for (back in 1 until windowSize) {
            val target = newestSeq - back
            if (target < 0) {
                return null
            }
            val entry = window.get((target % windowSize).toInt()) ?: return null
            if (entry.snapshot.seq != target) {
                // overwritten by a newer change while this read walked back
                return null
            }
            if (entry.recordedAtMs <= timeMs) {
                return entry.snapshot
            }
        }
        return null
    }

    /**
     * Registers a state declaration. The first declaration for a name wins for the rest of the process.
     */
    fun onDeclaration(declaration: StateDeclaration) {
        val counts = Counts()
        synchronized(lock) {
            val name = declaration.name
            if (!StateText.isValidName(name) || accounts.containsKey(name)) {
                counts.refusedDeclaration++
            } else {
                accounts[name] = Account(declaration, declaration.changeLimit.coerceAtLeast(0), keptKeys(declaration))
                declarations = declarations + (name to declaration)
            }
        }
        flush(counts)
    }

    /**
     * Records one update from a state's data source.
     */
    fun onUpdate(update: StateUpdate) {
        val counts = Counts()
        synchronized(lock) {
            recordLocked(update, counts)
        }
        flush(counts)
    }

    /**
     * Routes a hosted SDK's report for state [name] to its declaring data source, if that source accepts them.
     */
    fun onHostedReport(name: String, value: String, timeMs: Long) {
        val receiver = declarations[name]?.hostedReports
        if (receiver == null) {
            telemetryService.trackAppliedLimit(UNDECLARED, AppliedLimitType.DROP)
            return
        }
        receiver.onHostedReport(value, timeMs)
    }

    override fun begin(sink: StateJournalSink, partStartTimeMs: Long) {
        val counts = Counts()
        synchronized(lock) {
            if (journal != null) {
                counts.overlap = true
                closeLocked(counts)
            }
            openLocked(sink, partStartTimeMs, counts)
        }
        flush(counts)
    }

    override fun switchTo(sink: StateJournalSink, partStartTimeMs: Long) {
        val counts = Counts()
        synchronized(lock) {
            closeLocked(counts)
            openLocked(sink, partStartTimeMs, counts)
        }
        flush(counts)
    }

    override fun end() {
        val counts = Counts()
        synchronized(lock) {
            closeLocked(counts)
        }
        flush(counts)
    }

    private fun recordLocked(update: StateUpdate, counts: Counts) {
        val name = update.declaration.name
        val account = accounts[name]
        if (account == null || account.declaration !== update.declaration) {
            counts.undeclared++
            return
        }
        account.drops = add(account.drops, update.droppedChanges)

        val before = currentEntry.snapshot
        val index = account.index
        if (index >= 0 && before.holds(index, update.value, update.generated)) {
            if (update.droppedChanges <= 0) {
                counts.repeat++
            }
            return
        }
        val previous = if (index >= 0) JournalValue(name, before.value(index), before.isGenerated(index)) else null

        seq++
        val after = if (index >= 0) {
            before.withValueAt(seq, index, update.value, update.generated)
        } else {
            before.withNewState(seq, name, update.value, update.generated).also { account.index = it.size - 1 }
        }
        publish(after)

        val open = journal
        if (open == null) {
            account.notInSession = add(account.notInSession, 1)
            return
        }
        if (open.stopped) {
            return
        }
        account.lastSeqInPart = seq
        if (refusedByLimitLocked(account, open, update.timeMs, counts)) {
            return
        }
        listLocked(account, open, update, after, previous, counts)
    }

    /**
     * Lists a change in the open journal, and makes room for its event.
     */
    private fun listLocked(
        account: Account,
        open: OpenJournal,
        update: StateUpdate,
        after: StateSnapshot,
        previous: JournalValue?,
        counts: Counts,
    ) {
        account.listedInPart++
        open.listed++
        val record = JournalRecord.Change(
            seq = seq,
            timeMs = update.timeMs,
            name = account.declaration.name,
            value = update.value,
            generated = update.generated,
            attributes = keptAttributes(account, update.attributes),
        )
        val callback = events?.let { queue ->
            queue.changeEvent(record, after, previous) ?: run {
                counts.eventLeftOut++
                null
            }
        }
        appendLocked(open, record, callback, counts)
    }

    /**
     * Checks the state's own limit, then the global limit (which only counts listed changes). A refused change still
     * consumes its sequence number and updates the value; only the first refusal per limit in a part is recorded.
     */
    private fun refusedByLimitLocked(account: Account, open: OpenJournal, timeMs: Long, counts: Counts): Boolean {
        val name = account.declaration.name
        if (account.listedInPart >= account.limit) {
            counts.ownLimit++
            refuseLocked(account, open)
            if (!account.ownLimitReached) {
                account.ownLimitReached = true
                appendLocked(open, JournalRecord.LimitReached(name, account.limit, seq, timeMs), null, counts)
            }
            return true
        }
        if (open.listed >= globalLimit) {
            counts.globalLimit++
            refuseLocked(account, open)
            if (!open.globalLimitReached) {
                open.globalLimitReached = true
                appendLocked(open, JournalRecord.LimitReached(null, globalLimit, seq, timeMs), null, counts)
            }
            return true
        }
        return false
    }

    private fun refuseLocked(account: Account, open: OpenJournal) {
        account.refusedInPart = add(account.refusedInPart, 1)
        open.refusedTotal = add(open.refusedTotal, 1)
    }

    private fun openLocked(sink: StateJournalSink, partStartTimeMs: Long, counts: Counts) {
        val open = OpenJournal(sink)
        sink.stopListener = { onJournalStopped(open) }
        val snapshot = currentEntry.snapshot
        val values =
            List(snapshot.size) { JournalValue(snapshot.name(it), snapshot.value(it), snapshot.isGenerated(it)) }
        val notInSession = mutableListOf<JournalCount>()
        accounts.values.forEach { account ->
            if (account.notInSession > 0) {
                notInSession.add(JournalCount(account.declaration.name, account.notInSession))
            }
            account.notInSession = 0
            account.listedInPart = 0
            account.ownLimitReached = false
            account.lastSeqInPart = 0
        }
        journal = open
        val callback = if (snapshot.isEmpty()) null else events?.snapshotEvent(partStartTimeMs, snapshot)
        appendLocked(open, JournalRecord.Open(partStartTimeMs, snapshot.seq, values, notInSession), callback, counts)
    }

    private fun closeLocked(counts: Counts) {
        val open = journal ?: return
        journal = null
        val snapshot = currentEntry.snapshot
        val states = mutableListOf<ClosedState>()
        accounts.values.forEach { account ->
            if (account.refusedInPart > 0 || account.drops > 0) {
                val refused = account.refusedInPart > 0
                states.add(
                    ClosedState(
                        name = account.declaration.name,
                        refused = account.refusedInPart,
                        drops = account.drops,
                        ownLimit = if (account.ownLimitReached) account.limit else null,
                        finalValue = if (refused && account.index >= 0) {
                            JournalValue(account.declaration.name, snapshot.value(account.index), snapshot.isGenerated(account.index))
                        } else {
                            null
                        },
                        finalSeq = if (refused) account.lastSeqInPart else null,
                    ),
                )
            }
            account.refusedInPart = 0
            account.drops = 0
        }
        if (!open.stopped) {
            val close = JournalRecord.Close(
                lastSeq = seq,
                refusedTotal = open.refusedTotal,
                globalLimit = if (open.globalLimitReached) globalLimit else null,
                states = states,
            )
            appendLocked(open, close, null, counts)
        }
    }

    private fun appendLocked(
        open: OpenJournal,
        record: JournalRecord,
        callback: AppendCallback?,
        counts: Counts,
    ) {
        val handedOver = try {
            open.sink.append(record, callback)
        } catch (ignored: Throwable) {
            false
        }
        if (!handedOver) {
            open.stopped = true
            if (!open.stopCounted) {
                open.stopCounted = true
                counts.journalStopped++
            }
        }
    }

    private fun onJournalStopped(open: OpenJournal) {
        val counts = Counts()
        synchronized(lock) {
            open.stopped = true
            if (!open.stopCounted) {
                open.stopCounted = true
                counts.journalStopped++
            }
        }
        flush(counts)
    }

    private fun publish(snapshot: StateSnapshot) {
        val entry = WindowEntry(snapshot, clock.now())
        window.set((snapshot.seq % windowSize).toInt(), entry)
        currentEntry = entry
    }

    /**
     * The keys a state's changes may carry, as cut to length: two keys that are the same once cut count as one.
     */
    private fun keptKeys(declaration: StateDeclaration): Set<String> {
        val kept = LinkedHashSet<String>()
        for (key in declaration.attributeKeys) {
            if (kept.size == MAX_CHANGE_ATTRIBUTES) {
                break
            }
            if (!AppStateKeys.isReservedForChange(key)) {
                kept.add(StateText.cutKey(key))
            }
        }
        return kept
    }

    /**
     * The attributes a change keeps: those whose key, once cut, the state declared, the first of any that cut the same.
     */
    private fun keptAttributes(account: Account, attributes: Map<String, String>): List<JournalAttribute> {
        if (attributes.isEmpty() || account.keys.isEmpty()) {
            return emptyList()
        }
        val kept = ArrayList<JournalAttribute>(account.keys.size)
        for ((key, value) in attributes) {
            val cut = StateText.cutKey(key)
            if (cut in account.keys && kept.none { it.key == cut }) {
                kept.add(JournalAttribute(cut, StateText.cutValue(value)))
            }
        }
        return kept
    }

    private fun flush(counts: Counts) {
        repeat(counts.undeclared) { telemetryService.trackAppliedLimit(UNDECLARED, AppliedLimitType.DROP) }
        repeat(counts.refusedDeclaration) { telemetryService.trackAppliedLimit(DECLARATION, AppliedLimitType.DROP) }
        repeat(counts.repeat) { telemetryService.trackAppliedLimit(REPEAT, AppliedLimitType.DROP) }
        repeat(counts.ownLimit) { telemetryService.trackAppliedLimit(OWN_LIMIT, AppliedLimitType.DROP) }
        repeat(counts.globalLimit) { telemetryService.trackAppliedLimit(GLOBAL_LIMIT, AppliedLimitType.DROP) }
        repeat(counts.eventLeftOut) { telemetryService.trackAppliedLimit(EVENT_LEFT_OUT, AppliedLimitType.DROP) }
        repeat(counts.journalStopped) { telemetryService.trackAppliedLimit(JOURNAL_STOPPED, AppliedLimitType.DROP) }
        if (counts.overlap) {
            errorHandler.trackSdkError(
                SdkErrorType.StatePartOverlap,
                IllegalStateException("A session part's journal began before the last one ended"),
            )
        }
    }

    private fun add(count: Int, more: Int): Int {
        if (more <= 0) {
            return count
        }
        val sum = count.toLong() + more
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    companion object {
        const val GLOBAL_CHANGE_LIMIT: Int = 10_000
        const val WINDOW_SIZE: Int = 64
        const val MAX_CHANGE_ATTRIBUTES: Int = 7

        const val UNDECLARED: String = "state_undeclared_update"
        const val DECLARATION: String = "state_declaration"
        const val REPEAT: String = "state_repeat"
        const val OWN_LIMIT: String = "state_change_limit"
        const val GLOBAL_LIMIT: String = "state_global_change_limit"
        const val EVENT_LEFT_OUT: String = "state_change_event"
        const val JOURNAL_STOPPED: String = "state_journal_stopped"
        const val JOURNAL_UNREAD: String = "state_journal_unread"
    }
}
