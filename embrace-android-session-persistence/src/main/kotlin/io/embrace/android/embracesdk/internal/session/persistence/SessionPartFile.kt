package io.embrace.android.embracesdk.internal.session.persistence

/**
 * A file that makes up part of the telemetry persisted for one session part.
 */
enum class SessionPartFile(
    internal val fileName: String,
    internal val traceSection: String,
) {
    Metadata(METADATA_FILE_NAME, "mf-read-metadata"),
    CompletedSpans(COMPLETED_SPANS_FILE_NAME, "mf-read-completed-spans"),
    SpanSnapshots(SPAN_SNAPSHOTS_FILE_NAME, "mf-read-span-snapshots"),
}
