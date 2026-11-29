package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult

/**
 * What a session part's files decode to: the [envelope] to deliver, and [lastWrittenMs], the latest time any
 * of its files was written by the SDK clock, or null if none of them records one.
 *
 * [lastWrittenMs] is only needed to resurrect a part left by a process that died, but whether a part is dead
 * is only known once it has been decoded, so it is read for every part along with its envelope.
 */
class DecodedSessionPart(
    val envelope: Envelope<SessionPartPayload>,
    val lastWrittenMs: Long?,

    /**
     * What reading the part's state journal found, or null where the journal was not read.
     */
    val stateJournal: JournalReadResult? = null,
)
