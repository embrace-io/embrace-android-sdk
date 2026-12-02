package io.embrace.android.embracesdk.internal.otel.state

/**
 * Carries a span's state values to the processors and exporters that run while the span ends, which are handed the span and
 * nothing else. The span sets them on the thread that ends it, for the length of that call.
 */
class EndingSpanValues {

    private val current = ThreadLocal<StateSpanValues?>()

    fun current(): StateSpanValues? = current.get()

    inline fun <T> during(values: StateSpanValues?, action: () -> T): T {
        if (values == null) {
            return action()
        }
        // a processor can end another span on the same thread, so the outer span's values come back afterwards
        val outer = current()
        set(values)
        try {
            return action()
        } finally {
            set(outer)
        }
    }

    @PublishedApi
    internal fun set(values: StateSpanValues?) {
        if (values == null) {
            current.remove()
        } else {
            current.set(values)
        }
    }
}
