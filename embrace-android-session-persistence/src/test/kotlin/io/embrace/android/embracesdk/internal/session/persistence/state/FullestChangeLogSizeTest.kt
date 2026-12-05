@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * The size of the largest record of state changes the states the SDK has can make in one session part, as it is
 * uploaded.
 */
internal class FullestChangeLogSizeTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun `the fullest change log the sdk's states allow is under the upload limit once compressed`() {
        val partDir = tempFolder.newFolder()
        val random = Random(SEED)
        var sequence = 0L
        journalWriter(partDir).use { journal ->
            journal.append(opening(sequence = sequence), null)
            // every state at its own limit, with values no compression can shorten much
            STATE_LIMITS.forEach { (name, limit) ->
                repeat(limit) {
                    journal.append(change(++sequence, name = name, text = random.text(VALUE_LENGTH)), null)
                }
            }
            journal.append(close(lastSequence = sequence), null)
        }
        val contents = (StateJournalReader(FakeErrorHandler()).read(partDir) as StateJournalReadResult.Read).contents

        val changeLog = checkNotNull(StateChangeLogBuilderImpl().build(contents, sessionPartSpan()))

        assertEquals(STATE_LIMITS.values.sum(), changeLog.events?.size)
        val compressedBytes = gzip(TestPlatformSerializer().toJson(changeLog, Span.serializer()))
        assertTrue("$compressedBytes bytes", compressedBytes < UPLOAD_LIMIT_BYTES)
    }

    private fun gzip(json: String): Int {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return compressed.size()
    }

    private fun Random.text(length: Int): String = String(CharArray(length) { ALPHABET[nextInt(ALPHABET.length)] })

    private fun sessionPartSpan() = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaaaaa1",
        name = "emb-session",
        startTimeNanos = JOURNAL_PART_START_MS * 1_000_000,
        endTimeNanos = (JOURNAL_PART_START_MS + 60_000) * 1_000_000,
        attributes = listOf(Attribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "8CB4C22C53FEAE50D94E97B2A94E6B1E")),
    )

    private companion object {
        const val SEED = 20
        const val VALUE_LENGTH = 100
        const val UPLOAD_LIMIT_BYTES = 3 * 1024 * 1024
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

        // all three of the SDK's states, each with the most changes a part lists for it
        val STATE_LIMITS = linkedMapOf("network" to 100, "power" to 100, "screen-automatic" to 1_000)
    }
}
