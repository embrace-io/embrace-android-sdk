package io.embrace.android.embracesdk.internal.vitals.util

import java.util.concurrent.atomic.AtomicLongArray

/**
 * A lock-free tracker of the maximum value sampled since a point in time, for a small number of concurrently open
 * points in time. This is a highly efficient mechanism for tracking the `max(value)` of some sampled data over unknown periods of time.
 */
@JvmInline
internal value class MaxBuffer private constructor(
    private val buffer: AtomicLongArray,
) {
    /**
     * Create a new `MaxBuffer` with space for tracking [capacity] max values. If the number of active [stamp]s exceeds the [capacity] then
     * the oldest stamps are discarded. As such care needs to be taken to ensure that enough slots are available for all required consumers.
     */
    constructor(capacity: Int = DEFAULT_SLOT_COUNT) : this(
        AtomicLongArray(capacity + 1).apply {
            for (i in 1..capacity) {
                set(i, FREE)
            }
        },
    )

    /**
     * Records a value in a new generation, raising the maximum of every stamped generation. Negative values are
     * recorded as `0`.
     */
    fun sample(value: Int) {
        val sample = value.coerceAtLeast(0).toLong()
        do {
            val head = buffer.get(HEAD_INDEX)
            val next = ((head ushr GENERATION_SHIFT) + 1 shl GENERATION_SHIFT) or sample
        } while (!buffer.compareAndSet(HEAD_INDEX, head, next))

        // a free slot has every value bit set, so it is never raised
        for (i in 1..<buffer.length()) {
            do {
                val current = buffer.get(i)
                val raised = (current and GENERATION_MASK) or sample
            } while (current and VALUE_MASK < sample && !buffer.compareAndSet(i, current, raised))
        }
    }

    /**
     * Returns a stamp that represents the current time / generation in the buffer, to be passed to [takeMax] once.
     * Only values sampled after the stamp count towards it.
     *
     * The stamp claims a free slot. If there is none, the slot with the oldest generation is claimed instead,
     * invalidating the stamp that slot belonged to.
     */
    fun stamp(): Long {
        while (true) {
            val generation = buffer.get(HEAD_INDEX) ushr GENERATION_SHIFT
            var claimIndex = 0
            var claimSlot = 0L
            var oldestAge = -1L
            for (i in 1..<buffer.length()) {
                val slot = buffer.get(i)
                if (slot == FREE) {
                    claimIndex = i
                    claimSlot = slot
                    break
                }
                // masked so that the age stays correct once the 32-bit generation wraps around
                val age = (generation - (slot ushr GENERATION_SHIFT)) and VALUE_MASK
                if (age > oldestAge) {
                    claimIndex = i
                    claimSlot = slot
                    oldestAge = age
                }
            }
            if (buffer.compareAndSet(claimIndex, claimSlot, generation shl GENERATION_SHIFT)) {
                return generation
            }
        }
    }

    /**
     * Returns the maximum value sampled after the [stamp], and frees the stamp's slot, so the [stamp] is no longer
     * valid. If the [stamp] is not valid for this [MaxBuffer] this function returns `-1`.
     */
    fun takeMax(stamp: Long): Int {
        for (i in 1..<buffer.length()) {
            while (true) {
                val slot = buffer.get(i)
                if (slot == FREE || slot ushr GENERATION_SHIFT != stamp) {
                    break
                }
                // fails if a sample raised the slot since it was read, so read it again
                if (buffer.compareAndSet(i, slot, FREE)) {
                    return (slot and VALUE_MASK).toInt()
                }
            }
        }
        return INVALID
    }

    private companion object {
        const val DEFAULT_SLOT_COUNT = 7
        const val HEAD_INDEX = 0
        const val GENERATION_SHIFT = 32
        const val VALUE_MASK = 0xffffffffL
        const val GENERATION_MASK = VALUE_MASK.inv()
        const val INVALID = -1

        // a slot's value is at most Int.MAX_VALUE, so no claimed slot can have every bit set
        const val FREE = -1L
    }
}
