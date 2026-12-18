package io.embrace.android.embracesdk.internal.otel.logs

import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Carries the record [EmbraceLogRecordProcessor] exports to the app's own log processors, which run after it on the
 * same thread and the same record. Not every OpenTelemetry implementation can remove an attribute from a record, so
 * they are shown a view of it with Embrace's limits applied instead.
 *
 * A log emitted while another is processed, such as an SDK error raised during export or a log from an app's
 * processor, runs its own processors in between, so each thread keeps a short stack of views, each released once the
 * last of the app's processors has seen its record.
 */
internal class LimitedLogRecordHandoff {

    private val views = ThreadLocal<ArrayList<LimitedLogRecord>>()

    /**
     * Records [view] as how its record is to be seen until [release].
     */
    fun put(view: LimitedLogRecord) {
        val stack = views.get() ?: ArrayList<LimitedLogRecord>(1).also(views::set)
        // a processor chain that stopped part-way never released its views
        if (stack.size >= MAX_DEPTH) {
            stack.removeAt(0)
        }
        stack.add(view)
    }

    /**
     * [log] as the app's own log processors are to see it.
     */
    fun viewOf(log: ReadWriteLogRecord): ReadWriteLogRecord =
        views.get()?.lastOrNull { it.isViewOf(log) } ?: log

    /**
     * Forgets the view of [log], and any left above it by logs emitted while it was processed.
     */
    fun release(log: ReadWriteLogRecord) {
        val stack = views.get() ?: return
        val index = stack.indexOfLast { it.isViewOf(log) }
        if (index >= 0) {
            stack.subList(index, stack.size).clear()
        }
        if (stack.isEmpty()) {
            views.remove()
        }
    }

    private companion object {
        const val MAX_DEPTH = 8
    }
}
