package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File

/**
 * Applies [rollup] to the spans [read] finds in [fileName], and replaces the file if that changed any of them. The time the
 * file was last written is kept, as a rollup adds no telemetry.
 *
 * A file that is corrupt or past a limit is left alone, because rewriting it would discard whatever could not be read.
 *
 * Returns how many spans the new file holds, or null if the file was not replaced. The file must not be open for appending.
 */
internal fun rollUpSpanFile(
    partDir: File,
    fileName: String,
    maxBytes: Long,
    counters: FileWriteCounters,
    rollup: SpanRollup,
    read: (BufferedSource) -> DecodedSpans,
): Int? {
    val file = File(partDir, fileName)
    if (file.length() == 0L) {
        return null
    }
    val decoded = file.source().buffer().use(read)
    if (decoded.corruption != null || decoded.spanLimitReached) {
        return null
    }
    val spans = decoded.drainToPayload()
    val rolledUp = rollup.rollup(spans)
    if (rolledUp === spans) {
        return null
    }
    writeAtomically(partDir, fileName, maxBytes, counters) { stream ->
        stream.write(VERSION_HEADER)
        // encoded one at a time, so the spans are never all held as both payloads and protos
        rolledUp.forEach { span ->
            SpanCollection.ADAPTER.encode(stream, SpanCollection(spans = listOf(span.toProto())))
        }
        decoded.lastWrittenMs?.let { SpanCollection.ADAPTER.encode(stream, SpanCollection(written_at_ms = it)) }
    }
    return rolledUp.size
}
