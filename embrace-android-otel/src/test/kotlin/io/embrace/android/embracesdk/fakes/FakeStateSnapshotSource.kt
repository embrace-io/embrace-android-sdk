package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource

/**
 * Keeps every snapshot recorded through [record], so a time is placed by the last one recorded at or before it. Times before
 * [forgottenBeforeMs] are treated as older than anything kept.
 */
class FakeStateSnapshotSource : StateSnapshotSource {

    private val snapshots = mutableListOf(StateSnapshot.EMPTY)

    var forgottenBeforeMs: Long = Long.MIN_VALUE

    var currentReads: Int = 0
        private set

    val current: StateSnapshot
        get() = snapshots.last()

    fun record(timeMs: Long, vararg entries: StateEntry): StateSnapshot {
        val merged = LinkedHashMap<String, StateEntry>()
        current.entries.forEach { merged[it.name] = it }
        entries.forEach { merged[it.name] = it }
        return StateSnapshot(current.seq + 1, merged.values.toList(), timeMs).also { snapshots.add(it) }
    }

    override fun currentSnapshot(): StateSnapshot {
        currentReads++
        return current
    }

    override fun snapshotAt(timeMs: Long): StateSnapshot? {
        if (timeMs < forgottenBeforeMs) {
            return null
        }
        return snapshots.lastOrNull { it.recordedAtMs <= timeMs }
    }
}
