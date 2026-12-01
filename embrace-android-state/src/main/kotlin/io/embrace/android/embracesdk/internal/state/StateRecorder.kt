package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.journal.ChangeRecord
import io.embrace.android.embracesdk.internal.state.journal.CloseRecord
import io.embrace.android.embracesdk.internal.state.journal.ClosedState
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.state.journal.LimitRecord
import io.embrace.android.embracesdk.internal.state.journal.OpenRecord

/**
 * Orders every change of every declared state and holds every value.
 *
 * All mutation happens under one lock, and nothing done under it touches a file, the network or app code: it numbers the
 * change, publishes a new snapshot, applies the limits and puts records in queues. Readers take [current] or [window] with no
 * lock at all.
 */
class StateRecorder(
    private val clock: Clock,
    private val counter: StateCounter,
    private val globalLimit: Int = GLOBAL_LIMIT,
    val window: StateWindow = StateWindow(),
) {

    /**
     * What the replay of changes for an app's own exporters is told. Called under the recorder's lock, so an implementation
     * only queues.
     */
    interface ReplaySink {
        fun onPartOpened(writer: JournalWriter, ordinal: Long, partStartMs: Long, snapshot: StateSnapshot)
        fun onChange(
            writer: JournalWriter,
            ordinal: Long,
            change: ChangeRecord,
            snapshot: StateSnapshot,
            previous: StateValue?,
        )
    }

    private class StateInfo(val declaration: StateDeclaration) {
        var slotIndex: Int = -1
        var listedInPart: Int = 0
        var refusedInPart: Int = 0
        var droppedTally: Int = 0
        var notInSession: Int = 0
        var lastSeqInPart: Long = -1
        var ownLimitRecorded: Boolean = false
    }

    private class OpenJournal(val writer: JournalWriter) {
        var listed: Int = 0
        var refusedTotal: Int = 0
        var globalLimitRecorded: Boolean = false
    }

    private val lock = Any()

    @Volatile
    private var accepted: Map<String, StateDeclaration> = emptyMap()

    // guarded by lock
    private val infos = HashMap<String, StateInfo>()
    private val inOrder = ArrayList<StateInfo>()
    private var seq: Long = 0
    private var journal: OpenJournal? = null

    @Volatile
    var replay: ReplaySink? = null

    /** The current snapshot. */
    val current: StateSnapshot get() = window.newest

    /** The declaration accepted for [name], if any. */
    fun declarationFor(name: String): StateDeclaration? = accepted[name]

    /** Whether a journal is open. For tests and diagnostics. */
    val journalOpen: Boolean get() = synchronized(lock) { journal != null }

    fun onDeclaration(declaration: StateDeclaration) {
        val refused = synchronized(lock) {
            if (!StateDeclaration.isValidName(declaration.name) || accepted.containsKey(declaration.name)) {
                true
            } else {
                val info = StateInfo(declaration)
                infos[declaration.name] = info
                inOrder.add(info)
                accepted = accepted + (declaration.name to declaration)
                false
            }
        }
        if (refused) {
            counter.count(StateCounter.DECLARATION)
        }
    }

    fun onUpdate(update: StateUpdate) {
        var countAfter: String? = null
        synchronized(lock) {
            val name = update.declaration.name
            val info = infos[name]
            if (info == null || info.declaration !== update.declaration) {
                countAfter = StateCounter.UNDECLARED_UPDATE
                return@synchronized
            }
            if (update.droppedCount > 0) {
                info.droppedTally = saturatedAdd(info.droppedTally, update.droppedCount)
            }
            val snapshot = window.newest
            val previous = if (info.slotIndex >= 0) snapshot.value(info.slotIndex) else null
            if (previous == update.value) {
                if (update.droppedCount == 0) {
                    countAfter = StateCounter.REPEAT
                }
                return@synchronized
            }
            seq += 1
            val now = clock.now()
            val next = if (info.slotIndex < 0) {
                info.slotIndex = snapshot.size
                snapshot.withNewState(seq, now, StateSlot(name), update.value)
            } else {
                snapshot.withValue(seq, now, info.slotIndex, update.value)
            }
            window.add(next)
            countAfter = recordLocked(info, update, next, previous)
        }
        countAfter?.let(counter::count)
    }

    private fun recordLocked(info: StateInfo, update: StateUpdate, snapshot: StateSnapshot, previous: StateValue?): String? {
        val open = journal
        if (open == null) {
            info.notInSession = saturatedAdd(info.notInSession, 1)
            return null
        }
        if (open.writer.refusing) {
            return null
        }
        info.lastSeqInPart = seq
        val declaration = info.declaration
        if (info.listedInPart >= declaration.limit) {
            refuseLocked(info, open)
            if (!info.ownLimitRecorded) {
                info.ownLimitRecorded = true
                open.writer.handOver(LimitRecord(declaration.name, declaration.limit, seq, update.timeMs))
            }
            return StateCounter.CHANGE_LIMIT
        }
        if (open.listed >= globalLimit) {
            refuseLocked(info, open)
            if (!open.globalLimitRecorded) {
                open.globalLimitRecorded = true
                open.writer.handOver(LimitRecord(null, globalLimit, seq, update.timeMs))
            }
            return StateCounter.GLOBAL_CHANGE_LIMIT
        }
        info.listedInPart++
        open.listed++
        val record =
            ChangeRecord(seq, update.timeMs, declaration.name, update.value, keptAttributes(declaration, update))
        val ordinal = open.writer.handOver(record)
        if (ordinal > 0) {
            replay?.onChange(open.writer, ordinal, record, snapshot, previous)
        }
        return null
    }

    private fun refuseLocked(info: StateInfo, open: OpenJournal) {
        info.refusedInPart = saturatedAdd(info.refusedInPart, 1)
        open.refusedTotal = saturatedAdd(open.refusedTotal, 1)
    }

    private fun keptAttributes(declaration: StateDeclaration, update: StateUpdate): List<Pair<String, String>> {
        if (update.attributes.isEmpty() || declaration.attributeKeys.isEmpty()) {
            return emptyList()
        }
        val kept = ArrayList<Pair<String, String>>(declaration.attributeKeys.size)
        val seen = HashSet<String>()
        for ((rawKey, rawValue) in update.attributes) {
            val key = StateText.cutKey(rawKey)
            if (key in declaration.attributeKeys && seen.add(key)) {
                kept.add(key to StateText.cutValue(rawValue))
            }
        }
        return kept
    }

    /**
     * Opens a journal for a part that began at [partStartMs]. Returns false if one was still open, in which case it was
     * closed first.
     */
    fun beginJournal(writer: JournalWriter, partStartMs: Long): Boolean = synchronized(lock) {
        val wasOpen = journal != null
        if (wasOpen) {
            endLocked()
        }
        beginLocked(writer, partStartMs)
        !wasOpen
    }

    /**
     * Closes the open journal, if any.
     */
    fun endJournal() {
        synchronized(lock) {
            endLocked()
        }
    }

    /**
     * Closes the open journal and opens the next part's in one step, so no change can fall between the two.
     */
    fun switchJournal(writer: JournalWriter, partStartMs: Long) {
        synchronized(lock) {
            endLocked()
            beginLocked(writer, partStartMs)
        }
    }

    private fun beginLocked(writer: JournalWriter, partStartMs: Long) {
        val snapshot = window.newest
        val values = ArrayList<Pair<String, StateValue>>(snapshot.size)
        for (i in 0 until snapshot.size) {
            values.add(snapshot.slot(i).name to snapshot.value(i))
        }
        val notInSession = ArrayList<Pair<String, Int>>()
        for (info in inOrder) {
            if (info.notInSession > 0) {
                notInSession.add(info.declaration.name to info.notInSession)
            }
            info.notInSession = 0
            info.listedInPart = 0
            info.refusedInPart = 0
            info.ownLimitRecorded = false
            info.lastSeqInPart = -1
        }
        val open = OpenJournal(writer)
        journal = open
        val ordinal = writer.handOver(OpenRecord(snapshot.seq, partStartMs, values, notInSession))
        if (ordinal > 0 && !snapshot.isEmpty) {
            replay?.onPartOpened(writer, ordinal, partStartMs, snapshot)
        }
    }

    private fun endLocked() {
        val open = journal ?: return
        journal = null
        val snapshot = window.newest
        val states = ArrayList<ClosedState>()
        for (info in inOrder) {
            if (info.refusedInPart > 0 || info.droppedTally > 0) {
                val refused = info.refusedInPart > 0
                states.add(
                    ClosedState(
                        name = info.declaration.name,
                        refused = info.refusedInPart,
                        dropped = info.droppedTally,
                        ownLimit = if (info.ownLimitRecorded) info.declaration.limit else null,
                        finalValue = if (refused && info.slotIndex >= 0) snapshot.value(info.slotIndex) else null,
                        finalSeq = if (refused) info.lastSeqInPart else null,
                    ),
                )
            }
            info.refusedInPart = 0
            info.droppedTally = 0
            info.listedInPart = 0
            info.ownLimitRecorded = false
            info.lastSeqInPart = -1
        }
        open.writer.handOver(
            CloseRecord(
                lastSeq = seq,
                refusedTotal = open.refusedTotal,
                states = states,
                globalLimit = if (open.globalLimitRecorded) globalLimit else null,
            ),
        )
    }

    private fun saturatedAdd(a: Int, b: Int): Int = (a.toLong() + b.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    companion object {
        const val GLOBAL_LIMIT: Int = 10_000
    }
}
