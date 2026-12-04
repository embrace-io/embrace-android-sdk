package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateV2Constants

/**
 * Per-span holder of start and end state snapshots for the verbose rendering. Held only by the live
 * span itself (and any wrapper an external span processor chooses to retain), never in a global map.
 */
internal class SpanStateHolder(
    private val startSnapshot: StateSnapshot,
) {
    @Volatile
    var spanId: String? = null

    @Volatile
    private var endSnapshot: StateSnapshot? = null

    @Volatile
    private var ended: Boolean = false

    @Volatile
    private var cachedStartAttributes: Map<String, Any>? = null

    @Volatile
    private var cachedEndedAttributes: Map<String, Any>? = null

    fun onEnded(snapshot: StateSnapshot?) {
        endSnapshot = snapshot
        ended = true
    }

    fun hasVerboseAttributes(includeEnd: Boolean = ended): Boolean {
        if (!startSnapshot.isEmpty) {
            return true
        }
        if (includeEnd) {
            val end = endSnapshot
            if (end != null && end.seq > startSnapshot.seq && !end.isEmpty) {
                return true
            }
        }
        return false
    }

    fun currentVerboseAttributes(includeEnd: Boolean = ended): Map<String, Any> =
        if (includeEnd) {
            buildEndedVerboseAttributes()
        } else {
            buildStartVerboseAttributes()
        }

    fun buildStartVerboseAttributes(): Map<String, Any> {
        cachedStartAttributes?.let { return it }
        if (startSnapshot.isEmpty) {
            return emptyMap<String, Any>().also { cachedStartAttributes = it }
        }
        val entries = startSnapshot.entries
        val map = LinkedHashMap<String, Any>(entries.size * 2)
        for (i in entries.indices) {
            val entry = entries[i]
            if (entry.isSystem) {
                map[entry.valueTypeKey] = StateV2Constants.VALUE_TYPE_SYSTEM
            }
            map[entry.valueKey] = entry.value
        }
        cachedStartAttributes = map
        return map
    }

    fun buildEndedVerboseAttributes(): Map<String, Any> {
        cachedEndedAttributes?.let { return it }
        val startMap = buildStartVerboseAttributes()
        val end = endSnapshot
        if (end == null || end.seq <= startSnapshot.seq || end.isEmpty) {
            cachedEndedAttributes = startMap
            return startMap
        }
        val endEntries = end.entries
        var map: LinkedHashMap<String, Any>? = null
        for (i in endEntries.indices) {
            val endEntry = endEntries[i]
            val startEntry = startSnapshot.findEntry(endEntry.name)
            val differed = startEntry == null ||
                startEntry.value != endEntry.value ||
                startEntry.isSystem != endEntry.isSystem
            if (differed) {
                val target = map ?: LinkedHashMap<String, Any>(startMap.size + endEntries.size * 2).apply {
                    putAll(startMap)
                }.also { map = it }
                if (endEntry.isSystem) {
                    target[endEntry.endValueTypeKey] = StateV2Constants.VALUE_TYPE_SYSTEM
                }
                target[endEntry.endValueKey] = endEntry.value
            }
        }
        val resolved = map ?: startMap
        cachedEndedAttributes = resolved
        return resolved
    }

    companion object {
        private val endingHolder = ThreadLocal<SpanStateHolder?>()

        inline fun <R> withEnding(holder: SpanStateHolder?, block: () -> R): R {
            if (holder == null) {
                return block()
            }
            val previous = endingHolder.get()
            endingHolder.set(holder)
            return try {
                block()
            } finally {
                if (previous == null) {
                    endingHolder.remove()
                } else {
                    endingHolder.set(previous)
                }
            }
        }

        fun currentEnding(spanId: String): SpanStateHolder? {
            val holder = endingHolder.get() ?: return null
            return holder.takeIf { it.spanId == spanId }
        }
    }
}
