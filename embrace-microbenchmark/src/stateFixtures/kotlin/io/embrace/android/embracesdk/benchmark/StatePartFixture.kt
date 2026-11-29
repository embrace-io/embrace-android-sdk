@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.capture.state.StateChangeLog
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartFile
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.buildCompletedSpans
import io.embrace.android.embracesdk.internal.session.persistence.buildSessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.buildSpanSnapshots
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.io.File

/**
 * One finished session part with [stateCount] states that each changed [changesPerState] times, held as the new way records
 * it (a state journal and the change log built from it) or the old way (a span for each state).
 *
 * [baseEnvelope] is the same part with no state at all.
 */
internal class StatePartFixture(
    val mode: StateMode,
    val stateCount: Int,
    val changesPerState: Int,
    scratch: File,
    valueFor: ((state: Int, count: Int) -> String)? = null,
) {
    private val session = SimpleSessionFixture(completedSpanCount = BASE_SPANS, attributesPerSpan = 5, useKotlinSdk = true)

    /**
     * The session part span, carrying the part id the change log is keyed on.
     */
    val partSpan: Span = session.sessionSpan.copy(
        attributes = session.sessionSpan.attributes.orEmpty() + Attribute(EmbSessionAttributes.EMB_SESSION_PART_ID, PART_ID),
    )

    /**
     * The spans the old way makes for the states, or none.
     */
    val stateSpans: List<Span>

    /**
     * The bytes of the state journal, or null for the old way.
     */
    val journalBytes: ByteArray?

    /**
     * The `emb-states` span decoded from the journal file, or null when measuring per-state spans.
     */
    val changeLog: Span?

    init {
        StateRig(mode, stateCount, WorkerKind.INLINE, scratch).use { rig ->
            rig.valueFor = valueFor
            rig.resetState()
            rig.changeEach(changesPerState)
            if (mode.isNew) {
                rig.recorder.end()
                journalBytes = rig.journalBytes()
                val journal = (StateJournalReader.read(journalBytes) as JournalReadResult.Read).journal
                changeLog = StateChangeLog.build(partSpan, journal)
                stateSpans = emptyList()
            } else {
                journalBytes = null
                changeLog = null
                stateSpans = rig.endPartOldWay()
            }
        }
    }

    private val payload = checkNotNull(session.envelope.data)
    private val plainSpans = payload.spans.orEmpty().filter { it.spanId != session.sessionSpan.spanId } + partSpan

    /**
     * The part's payload with no state in it.
     */
    val baseEnvelope: Envelope<SessionPartPayload> = session.envelope.copy(data = payload.copy(spans = plainSpans))

    /**
     * The part's payload with what recorded state adds to it.
     */
    val envelope: Envelope<SessionPartPayload> =
        session.envelope.copy(data = payload.copy(spans = plainSpans + stateSpans + listOfNotNull(changeLog)))

    /**
     * The files the part is stored in, as the multi-file persistence writes them.
     */
    fun partFiles(): Map<SessionPartFile, ByteArray> {
        val files = mutableMapOf(
            SessionPartFile.METADATA to SessionMetadata.ADAPTER.encode(
                buildSessionMetadata(
                    metadata = session.metadata,
                    resource = session.resource,
                    directory = session.directory,
                    envelopeVersion = session.envelopeVersion,
                    envelopeType = session.envelopeType,
                    sharedLibSymbolMapping = null,
                ),
            ),
            SessionPartFile.SPAN_SNAPSHOTS to SpanCollection.ADAPTER.encode(buildSpanSnapshots(session.spanSnapshots)),
            SessionPartFile.COMPLETED_SPANS to SpanCollection.ADAPTER.encode(
                buildCompletedSpans(session.completedSpans + partSpan + stateSpans),
            ),
        )
        journalBytes?.let { files[SessionPartFile.STATE_JOURNAL] = it }
        return files
    }

    /**
     * What the states add to the part's completed spans file: the old way's state spans.
     */
    fun stateSpanFileBytes(): Int = SpanCollection.ADAPTER.encode(buildCompletedSpans(stateSpans)).size

    companion object {
        const val PART_ID = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11"
        const val BASE_SPANS = 10
    }
}
