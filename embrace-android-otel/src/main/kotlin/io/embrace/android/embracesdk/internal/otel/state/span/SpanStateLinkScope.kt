package io.embrace.android.embracesdk.internal.otel.state.span

/**
 * Hands a span's [SpanStateLink] to the span processors that are called while that span starts or ends. Those calls happen on
 * the starting or ending thread, before the start or end call returns, so the link only has to be reachable from that thread
 * for that long.
 *
 * Until a span has been linked nothing here touches a thread, which keeps span start and end as they were where state is not
 * captured this way.
 */
class SpanStateLinkScope {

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
     * Runs [action] with [link] as the current link, restoring whatever was current before. Inline, so that a span start or
     * end allocates no lambda.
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
