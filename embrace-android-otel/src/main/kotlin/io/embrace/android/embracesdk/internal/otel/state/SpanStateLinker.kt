package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshots

/**
 * Places a span's start and its end among the changes of state, and carries what a span shows of state from the
 * span to whatever of the app's is handed it.
 *
 * A span's processors and exporters run inside the call that starts or ends the span, on the thread that makes the
 * call. So a span hands its link over for the length of that call alone, and nothing keeps a list of running
 * spans to find it by.
 *
 * @param showsValues whether an app's own span processors and exporters are shown each state's value on a span
 */
class SpanStateLinker(
    private val stateSnapshots: StateSnapshots,
    val showsValues: Boolean,
) {
    private val handedOver = ThreadLocal<SpanStateLink?>()

    /**
     * What every state's value was at [timeMs], or null if that is no longer known.
     */
    fun snapshotAt(timeMs: Long): StateSnapshot? = stateSnapshots.at(timeMs)

    /**
     * Runs [action] with [link] as the link of the span that [action] starts or ends. A span with nothing to show
     * passes null, which hides the link of any span whose callback this call is made from.
     */
    fun <T> handOver(link: SpanStateLink?, action: () -> T): T {
        if (!showsValues) {
            return action()
        }
        // a processor can start or end another span from inside its own callback
        val outer = handedOver.get()
        if (link == null) {
            handedOver.remove()
        } else {
            handedOver.set(link)
        }
        try {
            return action()
        } finally {
            if (outer == null) {
                handedOver.remove()
            } else {
                handedOver.set(outer)
            }
        }
    }

    /**
     * The link of the span that is being started or ended on this thread, or null if it has none to show.
     */
    internal fun handedOver(): SpanStateLink? = if (showsValues) handedOver.get() else null
}
