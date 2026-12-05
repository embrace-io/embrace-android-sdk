package io.embrace.android.embracesdk.internal.state.changelog

import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * Worst-case `emb-states` span for the built-in states at their change limits, gzipped like an upload.
 */
internal class ChangeLogSizeTest {

    @Test
    fun `the fullest change log of the SDK's three states compresses to under 3 MB`() {
        val random = Random(SEED)
        val limits = mapOf("network" to 100, "power" to 100, "screen-automatic" to 1_000)
        val opening = JournalRecord.Opening(
            processIdentifier = "process-a",
            seq = 3,
            partStartMs = START_MS,
            values = limits.keys.map { JournalRecord.NamedValue(it, StateValue(random.text(), false)) },
            notInSessionCounts = limits.keys.map { JournalRecord.NamedCount(it, 1) },
        )
        var seq = opening.seq
        val changes = limits.flatMap { (name, limit) ->
            List(limit) {
                seq++
                val attributes = if (name == "screen-automatic") {
                    mapOf(
                        "smoothness.dropped_frames" to "${random.nextInt(1_000)}",
                        "smoothness.expected_frames" to "${random.nextInt(1_000)}",
                    )
                } else {
                    emptyMap()
                }
                JournalRecord.Change(seq, START_MS + seq, name, StateValue(random.text(), false), attributes)
            }
        }
        val journal = ReadJournal(
            opening = opening,
            changes = changes,
            limits = emptyList(),
            close = null,
            showsStopped = false,
            failedPartWay = false,
        )
        val changeLog = checkNotNull(ChangeLogBuilder().build(journal, partSpan()))
        assertEquals(1_200, changeLog.events?.size)

        val envelope = Envelope(type = "spans", data = SessionPartPayload(spans = listOf(changeLog)))
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { stream ->
            TestPlatformSerializer().toJson(envelope, Envelope.serializer(SessionPartPayload.serializer()), stream)
        }
        val compressed = bytes.size()
        assertTrue("compressed to $compressed bytes", compressed < THREE_MB)
    }

    private fun partSpan() = Span(
        traceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        spanId = "bbbbbbbbbbbbbbbb",
        name = "emb-session",
        startTimeNanos = START_MS * 1_000_000,
        endTimeNanos = (START_MS + 60_000) * 1_000_000,
        attributes = listOf(
            Attribute("emb.process_identifier", "process-a"),
            Attribute("emb.session_part_id", "0123456789ABCDEF0123456789ABCDEF"),
            Attribute("emb.user_session_id", "FEDCBA9876543210FEDCBA9876543210"),
        ),
    )

    private fun Random.text(): String = String(CharArray(VALUE_LENGTH) { ALPHABET[nextInt(ALPHABET.length)] })

    private companion object {
        const val SEED = 7
        const val START_MS = 1_700_000_000_000L
        const val VALUE_LENGTH = 100
        const val THREE_MB = 3 * 1024 * 1024
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    }
}
