package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.payload.Span
import kotlin.random.Random

/**
 * Maps thread blockage intervals to spans, reusing the previous mapping where possible.
 *
 * Completed intervals are immutable, so a [Span] is reused for as long as the sampler returns the
 * same interval instance. Clearing an interval's samples replaces the instance, so it gets remapped.
 */
internal class ThreadBlockageSpanCache(
    clock: Clock,
    private val random: Random,
    private val mapper: (ThreadBlockageInterval, String, String) -> Span = { interval, traceId, spanId ->
        mapIntervalToSpan(interval, clock, traceId, spanId)
    },
) {

    private val lock = Any()
    private var cache: Map<Long, Pair<ThreadBlockageInterval, Span>> = emptyMap()

    fun map(source: () -> List<ThreadBlockageInterval>): List<Pair<ThreadBlockageInterval, Span>> = synchronized(lock) {
        val intervals = source()
        val next = HashMap<Long, Pair<ThreadBlockageInterval, Span>>(intervals.size)
        val results = intervals.map { interval ->
            val key = interval.startTime
            if (next.containsKey(key)) {
                return@map Pair(interval, mapper(interval, generateId(16, random), generateId(8, random)))
            }
            val prev = cache[key]
            val span = when {
                prev == null -> mapper(interval, generateId(16, random), generateId(8, random))
                prev.first === interval -> prev.second
                else -> mapper(
                    interval,
                    prev.second.traceId ?: generateId(16, random),
                    prev.second.spanId ?: generateId(8, random),
                )
            }
            Pair(interval, span).also { next[key] = it }
        }
        cache = next
        results
    }

    fun clear(resetSource: () -> Unit) {
        synchronized(lock) {
            resetSource()
            cache = emptyMap()
        }
    }
}
