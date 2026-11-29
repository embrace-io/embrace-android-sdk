package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * Checks that the fullest change log the limits allow fits what a payload may weigh once compressed, with values that do
 * not repeat so that compression is not flattered.
 */
internal class StateChangeLogSizeTest {

    private val random = Random(SEED)

    @Test
    fun `the fullest change log the three states can list fits a payload`() {
        val changes = changesOf("network", 100) + changesOf("power", 100) +
            changesOf("screen-automatic", 1_000, attributeKeys = listOf("smoothness.dropped_frames", "smoothness.expected_frames"))
        val span = changeLog(changes)
        assertEquals(1_200, span.events?.size)
        assertTrue(compressedBytes(span) < MAX_COMPRESSED_PAYLOAD_BYTES)
    }

    @Test
    fun `a change log at the limit every state shares fits a payload`() {
        val changes = (0 until 10).flatMap { changesOf("state-$it", 1_000) }
        val span = changeLog(changes)
        assertEquals(GLOBAL_STATE_CHANGE_LIMIT, span.events?.size)
        assertTrue(compressedBytes(span) < MAX_COMPRESSED_PAYLOAD_BYTES)
    }

    private fun changesOf(state: String, count: Int, attributeKeys: List<String> = emptyList()): List<Pair<String, Map<String, String>>> =
        List(count) { state to attributeKeys.associateWith { random.nextInt(0, 10_000).toString() } }

    private fun changeLog(changes: List<Pair<String, Map<String, String>>>): Span {
        val states = changes.map { it.first }.distinct()
        val opening = StateJournalRecord.Opening(
            snapshot = StateSnapshot.of(START_SEQ, states.map { it to StateValue(value()) }),
            partStartTimeMs = START_TIME_MS,
            notInSessionCounts = states.associateWith { 1 },
        )
        val listed = changes.shuffled(random).mapIndexed { index, (state, attributes) ->
            StateJournalRecord.Change(START_SEQ + index + 1, START_TIME_MS + index, state, StateValue(value()), attributes)
        }
        val close = StateJournalRecord.Close(
            lastSeq = START_SEQ + listed.size,
            refusedChanges = states.size,
            globalLimit = GLOBAL_STATE_CHANGE_LIMIT,
            states = states.map { StateCloseEntry(it, 1, 0, 1_000, StateValue(value()), START_SEQ + listed.size) },
        )
        val sessionPartSpan = Span(
            startTimeNanos = START_TIME_MS * NANOS_IN_MILLI,
            endTimeNanos = (START_TIME_MS + listed.size) * NANOS_IN_MILLI,
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.session_part_id", "c".repeat(ID_LENGTH)),
                Attribute("emb.user_session_id", "d".repeat(ID_LENGTH)),
                Attribute("emb.process_identifier", "e".repeat(ID_LENGTH)),
            ),
        )
        return checkNotNull(buildStateChangeLog(StateJournalContents(opening, listed, emptyList(), close, false), sessionPartSpan))
    }

    /**
     * A value of 100 characters that no other value repeats.
     */
    private fun value(): String = String(CharArray(VALUE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })

    private fun compressedBytes(span: Span): Int {
        val json = TestPlatformSerializer().toJson(span, Span.serializer())
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(json.toByteArray()) }
        return compressed.size()
    }

    private companion object {
        const val SEED = 20
        const val VALUE_LENGTH = 100
        const val ID_LENGTH = 32
        const val START_SEQ = 1_000_000L
        const val START_TIME_MS = 1_700_000_000_000L
        const val NANOS_IN_MILLI = 1_000_000L
        const val MAX_COMPRESSED_PAYLOAD_BYTES = 3 * 1024 * 1024
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    }
}
