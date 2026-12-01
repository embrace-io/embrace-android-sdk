package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot

/**
 * The state readings one span was linked with: the snapshot that held at its start, and once it has ended the one that held
 * at its end. Whoever holds this sees the end reading appear when the span ends.
 */
class SpanStateLink(val start: StateSnapshot) {

    @Volatile
    var end: StateSnapshot? = null

    /**
     * Every state's value at the start, and for each state whose value at the end was another, that value too.
     */
    fun valueAttributes(): Map<String, Any> {
        val endSnapshot = end
        if (start.size == 0 && (endSnapshot == null || endSnapshot.size == 0)) {
            return emptyMap()
        }
        val attributes = LinkedHashMap<String, Any>()
        for (i in 0 until start.size) {
            val value = start.valueAt(i)
            attributes[start.valueKeyAt(i)] = value.text
            if (value.generated) {
                attributes[StateKeys.VALUE_TYPE_PREFIX + start.nameAt(i)] = StateKeys.SYSTEM_VALUE_TYPE
            }
        }
        if (endSnapshot != null && endSnapshot.sequence > start.sequence) {
            for (i in 0 until endSnapshot.size) {
                val name = endSnapshot.nameAt(i)
                val value = endSnapshot.valueAt(i)
                if (i >= start.size || start.valueAt(i) != value) {
                    attributes[StateKeys.END_VALUE_PREFIX + name] = value.text
                    if (value.generated) {
                        attributes[StateKeys.END_VALUE_TYPE_PREFIX + name] = StateKeys.SYSTEM_VALUE_TYPE
                    }
                }
            }
        }
        return attributes
    }
}

/**
 * Hands a span's [SpanStateLink] to the span processors that are called while that span starts or ends. Those calls happen on
 * the starting or ending thread, before the start or end call returns, so the link only has to be reachable from that thread
 * for that long.
 *
 * Until a span has been linked in this process nothing here touches a thread, which keeps span start and end as they were
 * where state is not captured this way.
 */
object SpanStateLinkScope {

    private val slot = object : ThreadLocal<Array<SpanStateLink?>>() {
        override fun initialValue(): Array<SpanStateLink?> = arrayOfNulls(1)
    }

    @PublishedApi
    @Volatile
    internal var inUse: Boolean = false

    /**
     * The link of the span that is starting or ending on this thread, if it has one.
     */
    fun current(): SpanStateLink? = if (inUse) slotOfThread()[0] else null

    /**
     * Runs [action] with [link] as the current link, restoring whatever was current before.
     */
    inline fun <T> with(link: SpanStateLink?, action: () -> T): T {
        if (link == null && !inUse) {
            return action()
        }
        val previous = swap(link)
        try {
            return action()
        } finally {
            swap(previous)
        }
    }

    @PublishedApi
    internal fun swap(link: SpanStateLink?): SpanStateLink? {
        if (link != null) {
            inUse = true
        }
        val holder = slotOfThread()
        val previous = holder[0]
        holder[0] = link
        return previous
    }

    private fun slotOfThread(): Array<SpanStateLink?> = checkNotNull(slot.get())
}
