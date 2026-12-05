package io.embrace.android.embracesdk.internal.state

/**
 * Immutable set of every state's value at a single sequence number, safe for lock-free reading across
 * threads. The packed string and payload stamp attributes are built lazily on first read and shared
 * by all subsequent logs until the next change.
 */
class StateSnapshot(
    val seq: Long,
    val recordedAtMs: Long,
    val entries: Array<StateEntry>,
) {
    @Volatile
    private var cachedPacked: String? = null

    @Volatile
    private var cachedSeqText: String? = null

    @Volatile
    var cachedPayloadStamp: Any? = null

    val isEmpty: Boolean
        get() = entries.isEmpty()

    fun packedString(): String? {
        if (entries.isEmpty()) {
            return null
        }
        cachedPacked?.let { return it }
        val built = StateValidation.buildPackedString(entries)
        cachedPacked = built
        return built
    }

    fun seqText(): String? {
        if (seq <= 0L) {
            return null
        }
        cachedSeqText?.let { return it }
        val built = seq.toString()
        cachedSeqText = built
        return built
    }

    fun findEntry(name: String): StateEntry? {
        for (i in entries.indices) {
            val entry = entries[i]
            if (entry.name == name) {
                return entry
            }
        }
        return null
    }

    fun indexOf(name: String): Int {
        for (i in entries.indices) {
            if (entries[i].name == name) {
                return i
            }
        }
        return -1
    }

    companion object {
        val EMPTY: StateSnapshot = StateSnapshot(
            seq = 0L,
            recordedAtMs = Long.MIN_VALUE,
            entries = emptyArray(),
        )
    }
}
