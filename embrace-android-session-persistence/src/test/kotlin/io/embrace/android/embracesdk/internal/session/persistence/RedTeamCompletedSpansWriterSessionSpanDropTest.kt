package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class RedTeamCompletedSpansWriterSessionSpanDropTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `exempt session span is not dropped when capped non-session spans exhaust byte budget first`() {
        val sessionsDir = tempFolder.newFolder("embrace_sessions")
        val clock = FakeClock()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val partDirectory = SessionPartDirectory(
            timestamp = 1726739283136L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val partDir = File(sessionsDir, partDirectory.dirName).apply { mkdirs() }

        val firstSpan = Span(spanId = "aaaaaaaaaaaaaaa1", name = "normal-1")
        val largeDroppedSpan = paddedSpan("aaaaaaaaaaaaaaa2", padding = 2048)
        val sessionSpan = Span(
            spanId = "aaaaaaaaaaaaaaa9",
            name = "emb-session",
            attributes = listOf(Attribute(key = "emb.type", data = "ux.session")),
        )

        val firstAppendSize = VERSION_HEADER_BYTES +
            recordSize(firstSpan.toProto()) +
            writtenAtSize(clock.now())
        val sessionAppendSize = recordSize(sessionSpan.toProto()) + writtenAtSize(clock.now())
        // Enough room for firstSpan + sessionSpan, NOT enough for firstSpan + largeDroppedSpan + sessionSpan.
        val maxBytes = firstAppendSize + sessionAppendSize + 100L

        val writer = CompletedSpansWriter(
            target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { partDirectory },
            errorHandler = errorHandler,
            maxBytes = maxBytes,
            maxRecordBytes = MAX_RECORD_BYTES,
            maxRecords = 1,
        )

        // Fill maxRecords = 1 with firstSpan.
        assertTrue(writer.write(listOf(firstSpan)))

        // Now records == maxRecords (allowed == 0). largeDroppedSpan will be discarded by capped(),
        // while sessionSpan is exempt from maxRecords and fits in the remaining byte budget.
        assertTrue(writer.write(listOf(largeDroppedSpan, sessionSpan)))

        val logFile = File(partDir, COMPLETED_SPANS_FILE_NAME)
        val decodedIds = logFile.source().buffer().use(::readCompletedSpans).spans.map(SpanProto::span_id)
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa9"), decodedIds)
    }
}
