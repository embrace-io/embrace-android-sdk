package io.embrace.android.embracesdk.internal.utils

/**
 * Adds [other] to this number, stopping at [Int.MAX_VALUE] instead of overflowing.
 */
fun Int.plusSaturated(other: Int): Int {
    val sum = toLong() + other.toLong()
    return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
}
