package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.journal.ChangeLogBuilder
import io.embrace.android.embracesdk.internal.state.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.state.journal.ReadJournal
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads a session part's state journal when the part is read for delivery, in a launch where the second version of state
 * capture runs, and turns it into what the part is delivered with.
 */
class StateJournalDelivery(
    private val reader: JournalReader,
    private val counter: StateCounter,
) {
    /** The parts whose journal this launch already counted as unread, so each is counted once. */
    private val countedUnread: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    fun read(partDir: File): ReadJournal? {
        return when (val result = reader.read(File(partDir, JournalWriter.FILE_NAME))) {
            JournalReadResult.Absent -> null
            JournalReadResult.Unusable -> {
                if (countedUnread.add(partDir.name)) {
                    counter.count(StateCounter.JOURNAL_UNREAD)
                }
                null
            }
            is JournalReadResult.Read -> result.journal
        }
    }

    /**
     * The values a native crash's log is stamped with when the crash ended the process that wrote [journal].
     */
    fun deadStamp(journal: ReadJournal): DeadProcessStamp {
        val values = journal.lastListedValues()
        return DeadProcessStamp(values.map { it.key to it.value }, journal.highestSeq(), journal.staleStates())
    }

    /**
     * Adds the change log built from [journal] to [envelope], taking its ids and times from the envelope's session part span.
     */
    fun withChangeLog(envelope: Envelope<SessionPartPayload>, journal: ReadJournal): Envelope<SessionPartPayload> {
        val sessionPartSpan = envelope.getSessionPartSpan() ?: return envelope
        val changeLog = ChangeLogBuilder.build(journal, sessionPartSpan) ?: return envelope
        return envelope.copy(data = envelope.data.copy(spans = envelope.data.spans.orEmpty() + changeLog))
    }
}
