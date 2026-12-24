package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.payload.Span

/** The record a span collection opens with, stamping the layout its spans are written in. */
internal val VERSION_HEADER: ByteArray =
    SpanCollection.ADAPTER.encode(SpanCollection(format_version = FORMAT_VERSION))

/** Bytes a collection costs before any span is written to it. */
internal val VERSION_HEADER_BYTES: Long = VERSION_HEADER.size.toLong()

/** Bytes a write to a collection costs to end with [writtenAtMs], the time it was written. */
internal fun writtenAtSize(writtenAtMs: Long): Long =
    SpanCollection.ADAPTER.encodedSize(SpanCollection(written_at_ms = writtenAtMs)).toLong()

/** Bytes [record] costs once framed as one span record of a collection. */
internal fun recordSize(record: SpanProto): Long =
    SpanCollection.ADAPTER.encodedSize(SpanCollection(spans = listOf(record))).toLong()

/**
 * The records to write for [spans], dropping any the collection cannot hold: one that would take it
 * past [budget], and one larger than [maxRecordBytes], which the reader stops at and so would cost
 * every record written after it. A span that does not fit costs only itself, so the session part
 * span, which is written last, can still fit when a larger span before it does not.
 *
 * [onDrop] is called for each span dropped, and is expected to report only the first of them, as a
 * collection that has filled up can go on to drop many more.
 */
internal fun spanRecords(
    spans: List<Span>,
    budget: Long,
    maxRecordBytes: Long,
    onDrop: () -> Unit,
): List<SpanProto> {
    val written = ArrayList<SpanProto>(spans.size)
    var remaining = budget
    for (span in spans) {
        val record = span.toProto()
        val size = recordSize(record)
        if (size > remaining || size > maxRecordBytes) {
            onDrop()
        } else {
            remaining -= size
            written.add(record)
        }
    }
    return written
}
