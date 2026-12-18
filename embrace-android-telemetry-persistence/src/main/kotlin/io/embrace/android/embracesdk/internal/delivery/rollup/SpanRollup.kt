package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span

/**
 * Applies each of [rules] in order. A rule that fails is reported and leaves its spans unchanged.
 */
class SpanRollup(
    private val rules: List<SpanRollupRule>,
    private val errorHandler: ErrorHandler,
) {

    /**
     * What each rule did to the last incomplete payload. The map is never modified once it is assigned.
     */
    @Volatile
    private var lastResults: Map<SpanRollupRule, RuleResult> = emptyMap()

    /**
     * Rolls up [spans], keeping their order. Returns the same instance if nothing changed.
     */
    fun rollup(spans: List<Span>): List<Span> {
        val result = applyRules(spans) { rule, input -> rule.rollup(input) }
        return when {
            result === spans -> spans
            else -> result.filterNotNull()
        }
    }

    /**
     * Rolls up the completed spans and snapshots in [payload] as one group, keeping each span in its original collection
     * and order. Returns the same instance if nothing changed.
     *
     * A session part is rolled up repeatedly while it is in progress, so a rule whose spans are the same instances as last
     * time is not run again. Nothing is retained after a [complete] payload, as the next one is for another session part.
     */
    fun rollup(payload: SessionPartPayload, complete: Boolean): SessionPartPayload {
        val completed = payload.spans.orEmpty()
        val all = completed + payload.spanSnapshots.orEmpty()
        val previous = lastResults
        val results = mutableMapOf<SpanRollupRule, RuleResult>()
        val result = applyRules(all) { rule, input ->
            val ruleResult = previous[rule]?.takeIf { it.input.hasSameInstances(input) } ?: RuleResult(input, rule.rollup(input))
            results[rule] = ruleResult
            ruleResult.output
        }
        lastResults = if (complete) emptyMap() else results
        if (result === all) {
            return payload
        }
        return payload.copy(
            spans = payload.spans?.let { result.subList(0, completed.size).filterNotNull() },
            spanSnapshots = payload.spanSnapshots?.let { result.subList(completed.size, result.size).filterNotNull() },
        )
    }

    /**
     * Returns a list the same size as [spans] where a removed span is null, or the same instance if nothing changed.
     */
    private inline fun applyRules(
        spans: List<Span>,
        runRule: (SpanRollupRule, List<Span>) -> List<Span?>,
    ): List<Span?> {
        var current: List<Span?> = spans
        rules.forEach { rule ->
            current = errorHandler.guardSdkCode(SdkErrorType.SpanRollupFail, current) { applyRule(rule, current, runRule) }
        }
        return current
    }

    private inline fun applyRule(
        rule: SpanRollupRule,
        spans: List<Span?>,
        runRule: (SpanRollupRule, List<Span>) -> List<Span?>,
    ): List<Span?> {
        val indices = mutableListOf<Int>()
        val input = mutableListOf<Span>()
        spans.forEachIndexed { index, span ->
            if (span != null && rule.appliesTo(span)) {
                indices.add(index)
                input.add(span)
            }
        }
        if (input.isEmpty()) {
            return spans
        }

        val output = runRule(rule, input)
        check(output.size == input.size) { "Rollup rule returned ${output.size} spans for ${input.size}" }
        if (output.hasSameInstances(input)) {
            return spans
        }
        return spans.toMutableList().apply {
            indices.forEachIndexed { i, index -> this[index] = output[i] }
        }
    }

    /**
     * Compares by identity, because comparing two spans by value walks all of their events.
     */
    private fun List<Span?>.hasSameInstances(other: List<Span?>): Boolean =
        size == other.size && indices.all { this[it] === other[it] }

    private class RuleResult(val input: List<Span>, val output: List<Span?>)
}
