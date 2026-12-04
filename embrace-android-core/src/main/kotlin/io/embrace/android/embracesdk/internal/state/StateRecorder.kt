package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.JournalStateSummary
import io.embrace.android.embracesdk.internal.state.journal.StateJournalLifecycle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Central state recorder that serializes all state changes across threads into one monotonic
 * sequence, publishes immutable snapshots into a lock-free 64-entry ring buffer for logs and spans,
 * enforces per-state and global limits, and drives per-part journals and optional external replay.
 */
class StateRecorder(
    private val clock: Clock,
    private val processIdentifierProvider: Provider<String>,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val replayEmitterProvider: Provider<StateReplayEmitter?> = { null },
    private val globalChangeLimit: Int = StateV2Constants.GLOBAL_CHANGE_LIMIT,
) : StateSnapshotReader, StateJournalLifecycle {

    private val recorderLock = Any()

    // ConcurrentHashMap allows reportHostedState() to locate a receiver without holding recorderLock.
    private val registeredStates = ConcurrentHashMap<String, RegisteredState>()

    private val window = AtomicReferenceArray<StateSnapshot>(WINDOW_SIZE).apply {
        set(0, StateSnapshot.EMPTY)
    }

    @Volatile
    private var current: StateSnapshot = StateSnapshot.EMPTY

    @Volatile
    private var writeIndex: Long = 0L

    // Guarded by recorderLock.
    private var sequence: Long = 0L
    private var activeJournal: StateJournalSink? = null
    private var activeJournalStopped: Boolean = false
    private val notInSessionCounts = LinkedHashMap<String, Int>()
    private val partTallies = LinkedHashMap<String, StatePartTally>()
    private var partListedCount: Int = 0
    private var partTotalRefused: Int = 0
    private var partGlobalLimitRecorded: Boolean = false

    fun subscribe(eventBus: EventBus) {
        eventBus.addHandler(StateBusKeys.DECLARATION, ::onDeclaration)
        eventBus.addHandler(StateBusKeys.UPDATE, ::onUpdate)
    }

    override fun currentSnapshot(): StateSnapshot = current

    override fun snapshotAt(timeMs: Long): StateSnapshot? {
        val latest = current
        if (timeMs >= latest.recordedAtMs) {
            return latest
        }
        val head = writeIndex
        val oldest = maxOf(0L, head - (WINDOW_SIZE - 1).toLong())
        var idx = head
        while (idx >= oldest) {
            val snap = window.get((idx and WINDOW_MASK).toInt()) ?: return null
            if (snap.seq != idx) {
                // Slot was overwritten by >= 64 newer changes while reading; timeMs left the window.
                return null
            }
            if (snap.recordedAtMs <= timeMs) {
                return snap
            }
            idx--
        }
        return null
    }

    override fun reportHostedState(name: String?, value: String?, timestampMs: Long) {
        val stateName = name ?: ""
        val receiver = registeredStates[stateName]?.declaration?.hostedReportReceiver
        if (receiver == null) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_UNDECLARED_UPDATE, AppliedLimitType.DROP)
            return
        }
        receiver.onHostedReport(value, timestampMs)
    }

    internal fun onDeclaration(declaration: StateDeclaration) {
        val rejected = synchronized(recorderLock) {
            val name = declaration.name
            if (!StateValidation.isValidStateName(name) || registeredStates.containsKey(name)) {
                true
            } else {
                registeredStates[name] = RegisteredState(
                    declaration = declaration,
                    maxChanges = declaration.maxChangesPerPart.coerceAtLeast(0),
                    declaredKeys = StateValidation.normalizeDeclaredKeys(declaration.attributeKeys),
                    valueKey = "${StateV2Constants.PREFIX_VALUE}$name",
                    valueTypeKey = "${StateV2Constants.PREFIX_VALUE_TYPE}$name",
                    endValueKey = "${StateV2Constants.PREFIX_END_VALUE}$name",
                    endValueTypeKey = "${StateV2Constants.PREFIX_END_VALUE_TYPE}$name",
                )
                false
            }
        }
        if (rejected) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_DECLARATION, AppliedLimitType.DROP)
        }
    }

    internal fun onUpdate(update: StateUpdate) {
        val replay = replayEmitterProvider()
        val outcome = synchronized(recorderLock) {
            processUpdateLocked(update, replay)
        }
        outcome.first?.let { telemetryService.trackAppliedLimit(it, AppliedLimitType.DROP) }
        outcome.second?.let { telemetryService.trackAppliedLimit(it, AppliedLimitType.DROP) }
    }

    private fun processUpdateLocked(
        update: StateUpdate,
        replay: StateReplayEmitter?,
    ): Pair<String?, String?> {
        val name = update.declaration.name
        val registered = registeredStates[name]
        if (registered == null || registered.declaration !== update.declaration) {
            return StateV2Constants.LIMIT_UNDECLARED_UPDATE to null
        }

        val drops = update.droppedByInstrumentation.coerceAtLeast(0)
        if (drops > 0 && !isActiveJournalStoppedLocked()) {
            val tally = getOrCreateTally(name, registered.maxChanges)
            tally.reportedDropCount = StateValidation.saturatingAdd(tally.reportedDropCount, drops)
        }

        val cutValue = StateValidation.truncateStateValue(update.value)
        val prevSnapshot = current
        val existingIdx = prevSnapshot.indexOf(name)
        val previousEntry = if (existingIdx >= 0) prevSnapshot.entries[existingIdx] else null
        if (previousEntry != null && previousEntry.value == cutValue && previousEntry.isSystem == update.isSystem) {
            return (if (drops == 0) StateV2Constants.LIMIT_REPEAT else null) to null
        }

        val newSnapshot = advanceSnapshotLocked(registered, existingIdx, cutValue, update.isSystem)
        return recordChangeInJournalLocked(registered, update, cutValue, newSnapshot, previousEntry, replay)
    }

    private fun advanceSnapshotLocked(
        registered: RegisteredState,
        existingIdx: Int,
        cutValue: String,
        isSystem: Boolean,
    ): StateSnapshot {
        val newSeq = ++sequence
        val recordedAtMs = clock.now()
        val prevEntries = current.entries
        val newEntry = StateEntry(
            name = registered.declaration.name,
            value = cutValue,
            isSystem = isSystem,
            valueKey = registered.valueKey,
            valueTypeKey = registered.valueTypeKey,
            endValueKey = registered.endValueKey,
            endValueTypeKey = registered.endValueTypeKey,
        )
        val newEntries = if (existingIdx >= 0) {
            prevEntries.copyOf().also { it[existingIdx] = newEntry }
        } else {
            prevEntries.copyOf(prevEntries.size + 1).also { it[prevEntries.size] = newEntry }
        }

        @Suppress("UNCHECKED_CAST")
        val newSnapshot = StateSnapshot(
            seq = newSeq,
            recordedAtMs = recordedAtMs,
            entries = newEntries as Array<StateEntry>,
        )
        window.set((newSeq and WINDOW_MASK).toInt(), newSnapshot)
        writeIndex = newSeq
        current = newSnapshot
        return newSnapshot
    }

    private fun recordChangeInJournalLocked(
        registered: RegisteredState,
        update: StateUpdate,
        cutValue: String,
        newSnapshot: StateSnapshot,
        previousEntry: StateEntry?,
        replay: StateReplayEmitter?,
    ): Pair<String?, String?> {
        val name = registered.declaration.name
        val journal = activeJournal
        if (journal == null) {
            val prevCount = notInSessionCounts[name] ?: 0
            notInSessionCounts[name] = StateValidation.saturatingAdd(prevCount, 1)
            return null to null
        }
        if (isActiveJournalStoppedLocked()) {
            return null to null
        }

        val tally = getOrCreateTally(name, registered.maxChanges)
        if (tally.listedCount >= registered.maxChanges) {
            return refuseByStateLimitLocked(journal, tally, registered.maxChanges, cutValue, update, newSnapshot.seq)
        }
        if (partListedCount >= globalChangeLimit) {
            return refuseByGlobalLimitLocked(journal, tally, cutValue, update, newSnapshot.seq)
        }

        return appendListedChangeLocked(journal, tally, registered, update, cutValue, newSnapshot, previousEntry, replay)
    }

    private fun refuseByStateLimitLocked(
        journal: StateJournalSink,
        tally: StatePartTally,
        limit: Int,
        cutValue: String,
        update: StateUpdate,
        seq: Long,
    ): Pair<String?, String?> {
        recordRefusalOnTally(tally, cutValue, update.isSystem, seq)
        var stopLimit: String? = null
        if (!tally.stateLimitRecorded) {
            tally.stateLimitRecorded = true
            val limitData = JournalLimitData(
                stateName = tally.name,
                limitValue = limit,
                seq = seq,
                timestampMs = update.timestampMs,
            )
            if (enqueueLimitGuarded(journal, limitData) == null) {
                activeJournalStopped = true
                if (claimJournalStop(journal)) {
                    stopLimit = StateV2Constants.LIMIT_JOURNAL_STOPPED
                }
            }
        }
        return StateV2Constants.LIMIT_STATE_CHANGE to stopLimit
    }

    private fun refuseByGlobalLimitLocked(
        journal: StateJournalSink,
        tally: StatePartTally,
        cutValue: String,
        update: StateUpdate,
        seq: Long,
    ): Pair<String?, String?> {
        recordRefusalOnTally(tally, cutValue, update.isSystem, seq)
        var stopLimit: String? = null
        if (!partGlobalLimitRecorded) {
            partGlobalLimitRecorded = true
            val limitData = JournalLimitData(
                stateName = null,
                limitValue = globalChangeLimit,
                seq = seq,
                timestampMs = update.timestampMs,
            )
            if (enqueueLimitGuarded(journal, limitData) == null) {
                activeJournalStopped = true
                if (claimJournalStop(journal)) {
                    stopLimit = StateV2Constants.LIMIT_JOURNAL_STOPPED
                }
            }
        }
        return StateV2Constants.LIMIT_GLOBAL_CHANGE to stopLimit
    }

    private fun recordRefusalOnTally(
        tally: StatePartTally,
        cutValue: String,
        isSystem: Boolean,
        seq: Long,
    ) {
        tally.refusedCount = StateValidation.saturatingAdd(tally.refusedCount, 1)
        tally.finalValue = cutValue
        tally.finalIsSystem = isSystem
        tally.finalSeq = seq
        partTotalRefused = StateValidation.saturatingAdd(partTotalRefused, 1)
    }

    private fun appendListedChangeLocked(
        journal: StateJournalSink,
        tally: StatePartTally,
        registered: RegisteredState,
        update: StateUpdate,
        cutValue: String,
        newSnapshot: StateSnapshot,
        previousEntry: StateEntry?,
        replay: StateReplayEmitter?,
    ): Pair<String?, String?> {
        tally.listedCount = StateValidation.saturatingAdd(tally.listedCount, 1)
        partListedCount = StateValidation.saturatingAdd(partListedCount, 1)

        val changeData = JournalChangeData(
            seq = newSnapshot.seq,
            timestampMs = update.timestampMs,
            stateName = registered.declaration.name,
            newValue = cutValue,
            isSystem = update.isSystem,
            attributes = StateValidation.filterChangeAttributes(update.attributes, registered.declaredKeys),
        )
        val handle = enqueueChangeGuarded(journal, changeData)
        if (handle == null) {
            activeJournalStopped = true
            val stopLimit = if (claimJournalStop(journal)) StateV2Constants.LIMIT_JOURNAL_STOPPED else null
            return stopLimit to null
        }

        val replayLimit = if (replay != null && !replay.enqueueChange(changeData, newSnapshot, previousEntry, handle)) {
            StateV2Constants.LIMIT_CHANGE_EVENT
        } else {
            null
        }
        return replayLimit to null
    }

    override fun openJournal(sink: StateJournalSink, partStartTimeMs: Long) {
        val (processId, replay) = resolveProvidersForPartStart(sink)
        var missedPreviousEnd = false
        var oldStopCount = false
        var newStopCount = false

        synchronized(recorderLock) {
            val previous = activeJournal
            if (previous != null) {
                missedPreviousEnd = true
                oldStopCount = closeActiveJournalLocked()
            }
            newStopCount = openNewJournalLocked(sink, partStartTimeMs, processId, replay)
        }

        if (missedPreviousEnd) {
            errorHandler.trackSdkError(
                SdkErrorType.SessionPartEndMissed,
                IllegalStateException("State journal opened while previous journal was still open"),
            )
        }
        if (oldStopCount) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
        if (newStopCount) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
    }

    override fun rotateJournal(nextSink: StateJournalSink, nextPartStartTimeMs: Long) {
        val (processId, replay) = resolveProvidersForPartStart(nextSink)
        var oldStopCount = false
        var newStopCount = false

        synchronized(recorderLock) {
            if (activeJournal != null) {
                oldStopCount = closeActiveJournalLocked()
            }
            newStopCount = openNewJournalLocked(nextSink, nextPartStartTimeMs, processId, replay)
        }

        if (oldStopCount) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
        if (newStopCount) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
    }

    private fun resolveProvidersForPartStart(sink: StateJournalSink): Pair<String, StateReplayEmitter?> = try {
        processIdentifierProvider() to replayEmitterProvider()
    } catch (exc: Throwable) {
        synchronized(recorderLock) {
            activeJournal = sink
            activeJournalStopped = true
            notInSessionCounts.clear()
            partListedCount = 0
            partTotalRefused = 0
            partGlobalLimitRecorded = false
            partTallies.clear()
        }
        throw exc
    }

    override fun closeJournal() {
        val stopCount = synchronized(recorderLock) {
            closeActiveJournalLocked()
        }
        if (stopCount) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
    }

    private fun openNewJournalLocked(
        sink: StateJournalSink,
        partStartTimeMs: Long,
        processId: String,
        replay: StateReplayEmitter?,
    ): Boolean {
        val snapshot = current
        val notInSession = if (notInSessionCounts.isEmpty()) {
            emptyMap()
        } else {
            LinkedHashMap(notInSessionCounts).also { notInSessionCounts.clear() }
        }
        partListedCount = 0
        partTotalRefused = 0
        partGlobalLimitRecorded = false
        activeJournal = sink
        activeJournalStopped = sink.isStopped

        val openData = JournalOpenData(
            processIdentifier = processId,
            initialSeq = snapshot.seq,
            partStartTimeMs = partStartTimeMs,
            initialValues = snapshot.entries.asList(),
            notInSessionCounts = notInSession,
        )
        val openHandle = enqueueOpenGuarded(sink, openData)
        if (openHandle == null) {
            activeJournalStopped = true
            return claimJournalStop(sink)
        }
        if (!snapshot.isEmpty) {
            replay?.enqueueSnapshot(partStartTimeMs, snapshot, openHandle)
        }
        return false
    }

    private fun closeActiveJournalLocked(): Boolean {
        val journal = activeJournal ?: return false
        val wasStopped = activeJournalStopped || journal.isStopped
        activeJournal = null
        activeJournalStopped = false

        var stopClaimed = false
        if (!wasStopped) {
            val summaries = buildList {
                for (tally in partTallies.values) {
                    if (tally.refusedCount > 0 || tally.reportedDropCount > 0) {
                        add(
                            JournalStateSummary(
                                name = tally.name,
                                refusedCount = tally.refusedCount,
                                reportedDropCount = tally.reportedDropCount,
                                stateLimit = if (tally.stateLimitRecorded) tally.declaredLimit else null,
                                finalValue = if (tally.refusedCount > 0) tally.finalValue else null,
                                finalIsSystem = tally.finalIsSystem,
                                finalSeq = if (tally.refusedCount > 0) tally.finalSeq else null,
                            ),
                        )
                    }
                }
            }
            val closeData = JournalCloseData(
                lastSeq = sequence,
                totalRefused = partTotalRefused,
                globalLimit = if (partGlobalLimitRecorded) globalChangeLimit else null,
                stateSummaries = summaries,
            )
            if (enqueueCloseGuarded(journal, closeData) == null) {
                stopClaimed = claimJournalStop(journal)
            }
        }

        partTallies.clear()
        partListedCount = 0
        partTotalRefused = 0
        partGlobalLimitRecorded = false
        return stopClaimed
    }

    private fun getOrCreateTally(name: String, declaredLimit: Int): StatePartTally =
        partTallies.getOrPut(name) { StatePartTally(name, declaredLimit) }

    private fun enqueueOpenGuarded(sink: StateJournalSink, data: JournalOpenData) =
        runCatching { sink.enqueueOpen(data) }.getOrNull()

    private fun enqueueChangeGuarded(sink: StateJournalSink, data: JournalChangeData) =
        runCatching { sink.enqueueChange(data) }.getOrNull()

    private fun enqueueLimitGuarded(sink: StateJournalSink, data: JournalLimitData) =
        runCatching { sink.enqueueLimit(data) }.getOrNull()

    private fun enqueueCloseGuarded(sink: StateJournalSink, data: JournalCloseData) =
        runCatching { sink.enqueueClose(data) }.getOrNull()

    private fun isActiveJournalStoppedLocked(): Boolean =
        activeJournalStopped || activeJournal?.isStopped == true

    private fun claimJournalStop(sink: StateJournalSink): Boolean =
        if (sink is StateJournalWriter) sink.claimStopCount() else true

    private class RegisteredState(
        val declaration: StateDeclaration,
        val maxChanges: Int,
        val declaredKeys: Set<String>,
        val valueKey: String,
        val valueTypeKey: String,
        val endValueKey: String,
        val endValueTypeKey: String,
    )

    private class StatePartTally(
        val name: String,
        val declaredLimit: Int,
    ) {
        var listedCount: Int = 0
        var refusedCount: Int = 0
        var reportedDropCount: Int = 0
        var stateLimitRecorded: Boolean = false
        var finalValue: String? = null
        var finalIsSystem: Boolean = false
        var finalSeq: Long = 0L
    }

    private companion object {
        private const val WINDOW_SIZE: Int = StateV2Constants.SNAPSHOT_WINDOW_SIZE
        private const val WINDOW_MASK: Long = (WINDOW_SIZE - 1).toLong()
    }
}
