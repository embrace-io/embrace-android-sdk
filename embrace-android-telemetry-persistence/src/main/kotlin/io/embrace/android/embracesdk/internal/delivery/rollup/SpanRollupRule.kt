package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.internal.payload.Span

/**
 * Reduces how much data a group of related spans holds, for example by keeping detail on only the most valuable ones.
 *
 * A rule can be applied several times to the same spans, and to only some of a session part's spans before it is applied
 * to all of them. Implementations must therefore be:
 *
 * - Idempotent: applying the rule to its own output changes nothing.
 * - Monotonic: a span that is reduced or removed when the rule sees some of the spans must also be reduced or removed
 * when it sees any larger set that contains them.
 */
interface SpanRollupRule {

    /**
     * Whether this rule should receive [span].
     */
    fun appliesTo(span: Span): Boolean

    /**
     * Rolls up [spans], which are only those that [appliesTo] accepted. Each element of the result replaces the span at
     * the same index, or removes it if null. An unchanged span must be returned as the same instance.
     */
    fun rollup(spans: List<Span>): List<Span?>
}
