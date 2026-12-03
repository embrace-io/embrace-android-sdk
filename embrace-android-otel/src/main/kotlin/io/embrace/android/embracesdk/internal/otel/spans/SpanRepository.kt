package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.utils.threadSafeToList
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Queue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stores the spans of the current session. Two distinct representations are held:
 *
 * - [EmbraceSdkSpan] instances: the in-progress and completed Embrace span objects, tracked so their
 *   references can be retrieved by their associated spanId. Accessed via the `*EmbraceSpan(s)` methods.
 * - [Span]: the completed spans exported through the OTel pipeline that are pending delivery
 *   off-device, excluding any batch a listener has taken ownership of. Accessed via the
 *   `*OtelSpan(s)` methods.
 */
class SpanRepository(
    private val errorHandler: ErrorHandler,
) {
    private val spans: ConcurrentMap<String, EmbraceSdkSpan> = ConcurrentHashMap()
    private val spanChangeListeners = CopyOnWriteArrayList<(EmbraceSdkSpan) -> Unit>()

    private val completedSpanData: Queue<Span> = ConcurrentLinkedQueue()

    // ids of spans whose end is in progress, which a clearing of completed spans leaves alone
    private val ending: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val flushLock = Any()
    private val completedSpansListeners = CopyOnWriteArrayList<(List<Span>) -> Boolean>()

    /**
     * Track the [EmbraceSpan] if it has been started and it's not already tracked.
     */
    fun trackStartedEmbraceSpan(embraceSpan: EmbraceSdkSpan) {
        val spanId = embraceSpan.spanId ?: return
        val existing = spans.putIfAbsent(spanId, embraceSpan)
        if (existing != null && existing !== embraceSpan) {
            errorHandler.trackSdkError(
                SdkErrorType.DuplicateSpanIds,
                IllegalStateException("Span ID already tracked by another span"),
            )
        }
    }

    /**
     * Runs [action], which ends [embraceSpan], and keeps the span tracked until it returns. A span stops recording
     * part way through its end, before its processors and exporters have run, and they look it up here: without this a
     * clearing of completed spans on another thread could remove it from under them.
     */
    fun keepWhileEnding(embraceSpan: EmbraceSdkSpan, action: () -> Unit) {
        val spanId = embraceSpan.spanId
        if (spanId == null) {
            action()
            return
        }
        ending.add(spanId)
        try {
            action()
        } finally {
            ending.remove(spanId)
        }
    }

    /**
     * Stop tracking [embraceSpan], so it no longer appears among the active or completed spans.
     */
    fun untrackEmbraceSpan(embraceSpan: EmbraceSdkSpan) {
        val spanId = embraceSpan.spanId ?: return
        spans.remove(spanId, embraceSpan)
    }

    /**
     * Return the [EmbraceSdkSpan] with the corresponding [spanId] if it's tracked. Return null otherwise.
     */
    fun getEmbraceSpan(spanId: String): EmbraceSdkSpan? = spans[spanId]

    /**
     * Get a list of active spans that are being tracked
     */
    fun getActiveEmbraceSpans(): List<EmbraceSdkSpan> {
        return spans.values.filter { it.isRecording }
    }

    /**
     * Get a list of completed spans that are being tracked.
     */
    fun getCompletedEmbraceSpans(): List<EmbraceSdkSpan> {
        return spans.values.filterNot { it.isRecording }
    }

    /**
     * Stop any active span whose timeout deadline has passed, marking it as failed. The span's end
     * time is set to its deadline (start + timeout) so its duration reflects the configured timeout
     * regardless of when the sweep runs. Spans with no timeout are untouched.
     */
    fun stopTimedOutSpans(now: Long) {
        getActiveEmbraceSpans().forEach { span ->
            val mode = span.terminationMode
            val startTimeMs = span.getStartTimeMs()
            if (mode is SpanTerminationMode.Timeout && startTimeMs != null) {
                val deadlineMs = startTimeMs + mode.timeoutMs
                if (now >= deadlineMs) {
                    errorHandler.guardSdkCode(SdkErrorType.SpanStopFail) { span.stopWithErrorCode(ErrorCodeAttribute.Failure, deadlineMs) }
                }
            }
        }
    }

    /**
     * Stop the existing active spans and mark them as failed
     */
    fun failActiveEmbraceSpans(failureTimeMs: Long) {
        getActiveEmbraceSpans().filterNot { it.hasEmbraceAttribute(EmbType.Ux.Session) }.forEach { span ->
            errorHandler.guardSdkCode(SdkErrorType.SpanStopFail) {
                span.stopWithErrorCode(ErrorCodeAttribute.Failure, failureTimeMs)
            }
        }
    }

    /**
     * Clear the completed spans this repository is tracking
     */
    fun clearCompletedEmbraceSpans() {
        val iterator = spans.values.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (!candidate.isRecording && candidate.spanId !in ending) {
                iterator.remove()
            }
        }
    }

    /**
     * Registers a [listener] invoked with a span immediately after any of its state has changed,
     * including its start and stop. The caller is responsible for deriving initial state.
     *
     * The listener is invoked on the thread that mutated the span and must not block or perform I/O.
     */
    fun addSpanChangeListener(listener: (EmbraceSdkSpan) -> Unit) {
        spanChangeListeners.add(listener)
    }

    /**
     * Call to notify the repository that the state of [span] has changed.
     */
    fun notifySpanChanged(span: EmbraceSdkSpan) {
        spanChangeListeners.forEach { listener ->
            notifyListener(listener, span)
        }
    }

    /**
     * Automatically terminates root spans
     */
    fun autoTerminateEmbraceSpans(now: Long) {
        val roots = buildSpanTree()
        terminateSpansIfRequired(now, roots.filter { it.span.autoTerminationMode == AutoTerminationMode.ON_BACKGROUND })
    }

    /**
     * Stores [Span] for spans that have been completed and exported. Supports concurrent invocations.
     */
    fun storeCompletedOtelSpans(spans: List<Span>): StoreDataResult {
        synchronized(flushLock) {
            val stored = errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, false) {
                completedSpanData += spans
                true
            }
            if (!stored) {
                return StoreDataResult.FAILURE
            }
            handOver(spans, completedSpansListeners)
        }
        return StoreDataResult.SUCCESS
    }

    /**
     * Registers a [listener] invoked with each batch of completed [Span] immediately after it has
     * been stored, so that spans can be persisted. It returns whether it has taken ownership of the
     * batch, in which case this repository stops retaining it.
     *
     * Spans already stored when the listener registers are handed to it as one batch upon registration.
     *
     * The listener runs under the flush lock, so it must not block or perform I/O.
     */
    fun addCompletedOtelSpansListener(listener: (List<Span>) -> Boolean) {
        synchronized(flushLock) {
            completedSpansListeners.add(listener)
            handOver(completedOtelSpans(), listOf(listener))
        }
    }

    /**
     * Offers [spans] to [listeners], dropping the stored copy once one of them takes ownership.
     */
    private fun handOver(spans: List<Span>, listeners: List<(List<Span>) -> Boolean>) {
        if (spans.isEmpty()) {
            return
        }
        val owned = listeners.fold(false) { owned, listener ->
            notifyOwningListener(listener, spans) || owned
        }
        if (owned) {
            dropStored(spans)
        }
    }

    /**
     * Removes [spans] from [completedSpanData] by identity. [Span] is a data class whose `equals`
     * walks its attributes, events and links, so removing by equality would deep-compare every
     * stored span against every span in the batch, on the thread that ended the span.
     */
    private fun dropStored(spans: List<Span>) {
        val batch = Collections.newSetFromMap(IdentityHashMap<Span, Boolean>())
        batch.addAll(spans)
        val iterator = completedSpanData.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() in batch) {
                iterator.remove()
            }
        }
    }

    private fun <T> notifyListener(listener: (T) -> Unit, value: T) {
        errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail) { listener(value) }
    }

    private fun notifyOwningListener(listener: (List<Span>) -> Boolean, spans: List<Span>): Boolean {
        return errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, false) { listener(spans) }
    }

    /**
     * Returns the list of the currently stored completed [Span].
     */
    fun completedOtelSpans(): List<Span> = completedSpanData.threadSafeToList()

    /**
     * Returns and clears the currently stored completed [Span]. The clearing and returning is
     * atomic, i.e. spans cannot be added during this operation.
     */
    fun flushOtelSpans(): List<Span> {
        synchronized(flushLock) {
            val count = completedSpanData.size
            val flushed = ArrayList<Span>(count)
            repeat(count) { completedSpanData.poll()?.let(flushed::add) }
            return flushed
        }
    }

    /**
     * Terminates any spans & their descendants that are set to auto terminate on the process entering the background.
     *
     * The root span and their descendants are terminated via depth-first traversal. The end time is guaranteed
     * to be the same for any auto-terminated spans.
     */
    private fun terminateSpansIfRequired(endTimeMs: Long, nodes: List<SpanNode>) {
        nodes.forEach { node ->
            if (node.span.isRecording) {
                errorHandler.guardSdkCode(SdkErrorType.SpanStopFail) { node.span.stop(endTimeMs = endTimeMs) }
            }
            terminateSpansIfRequired(endTimeMs, node.children)
        }
    }

    private fun buildSpanTree(): List<SpanNode> {
        // first, create nodes individually by getting all active spans, then adding them to all completed spans
        val allSpans = spans.values
        val nodes = allSpans.map { SpanNode(it, mutableListOf()) }.associateBy(SpanNode::span)
        val roots = mutableListOf<SpanNode>()

        // then build relationships between nodes
        allSpans.forEach { span ->
            nodes[span]?.let { node ->
                if (span.parent != null) {
                    nodes[span.parent]?.children?.add(node)
                } else {
                    roots.add(node)
                }
            }
        }
        // finally, return a list of root nodes
        return roots.toList()
    }

    private data class SpanNode(
        val span: EmbraceSpan,
        val children: MutableList<SpanNode>,
    )
}
