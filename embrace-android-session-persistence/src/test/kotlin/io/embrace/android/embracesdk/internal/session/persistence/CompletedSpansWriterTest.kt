package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSpanRollupRule
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

internal class CompletedSpansWriterTest {

    private companion object {
        private const val COMPLETED_SPANS_FILE_NAME = "completed_spans.pb"
        private const val TIMESTAMP = 1726739283136L
        private const val UUID = "c2610cd1-389f-422a-bfbc-25312c7a599a"
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val SESSION_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val BLOCKAGE_NAME = "thread-blockage"
        private const val BLOCKAGE_BYTES = 900 * 1024
        private const val MAX_BLOCKAGES_WITH_SAMPLES = 5

        private val partDirectory = SessionPartDirectory(
            timestamp = TIMESTAMP,
            uuid = UUID,
            userSessionId = USER_SESSION_ID,
            sessionPartId = SESSION_PART_ID,
        )

        private val completed = listOf(fullyPopulatedSpan)

        private val oversized = paddedSpan("aaaaaaaaaaaaaaa2", padding = 4096)

        private val twoSpanBudget = spanCollectionHeader().size + 2L * SpanCollection.ADAPTER.encode(
            SpanCollection(
                spans = listOf(span("aaaaaaaaaaaaaaa1").toProto()),
                written_at_ms = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            ),
        ).size

        private fun span(id: String, name: String = "emb-network-request") =
            fullyPopulatedSpan.copy(spanId = id, name = name)

        /** A blockage that lasted [index] seconds, with samples of [bytes]. */
        private fun blockage(index: Int, bytes: Int = BLOCKAGE_BYTES) = fullyPopulatedSpan.copy(
            spanId = paddedSpanId(index),
            name = BLOCKAGE_NAME,
            endTimeNanos = checkNotNull(fullyPopulatedSpan.startTimeNanos) + index * 1_000_000_000L,
            events = listOf(SpanEvent("sample", 1L, listOf(Attribute("stack", "x".repeat(bytes))))),
        )

        private fun keepSamplesOnLongest(spans: List<Span>): List<Span> {
            val longest = spans.sortedByDescending(Span::endTimeNanos).take(MAX_BLOCKAGES_WITH_SAMPLES).toSet()
            return spans.map { if (it in longest || it.events.isNullOrEmpty()) it else it.copy(events = emptyList()) }
        }
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var writer: CompletedSpansWriter
    private lateinit var rule: FakeSpanRollupRule
    private lateinit var rollup: SpanRollup

    @Volatile
    private var activePart: SessionPartDirectory? = partDirectory

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        activePart = partDirectory
        rule = FakeSpanRollupRule(BLOCKAGE_NAME, ::keepSamplesOnLongest)
        rollup = SpanRollup(listOf(rule), errorHandler)
        writer = CompletedSpansWriter(target { activePart }, errorHandler, rollup)
        createPartDir(partDirectory)
    }

    @Test
    fun `the completed spans are written into the session part directory`() {
        assertTrue(write())
        assertTrue(logFile().isFile)
        assertNoSdkErrors()
    }

    @Test
    fun `every span field survives the log`() {
        write()
        assertEquals(listOf(fullyPopulatedSpanProto), readLog())
    }

    @Test
    fun `a span with no populated fields is logged`() {
        assertTrue(write(spans = listOf(Span())))
        assertEquals(listOf(SpanProto()), readLog())
    }

    @Test
    fun `spans logged in one call keep their order`() {
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"), span("aaaaaaaaaaaaaaa2"))))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map { it.span_id })
    }

    @Test
    fun `later writes append to the log rather than replacing it`() {
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        clock.tick(1000)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"), span("aaaaaaaaaaaaaaa3"))))
        clock.tick(1000)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa4"))))

        assertEquals(
            listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2", "aaaaaaaaaaaaaaa3", "aaaaaaaaaaaaaaa4"),
            readLog().map { it.span_id },
        )
        assertEquals(clock.now(), decodeLog().lastWrittenMs)
        assertNoSdkErrors()
    }

    @Test
    fun `an empty list creates no log at all`() {
        assertTrue(write(spans = emptyList()))
        assertFalse(logFile().exists())
        assertNoSdkErrors()
    }

    @Test
    fun `an empty list leaves the spans already logged in place`() {
        write()
        assertTrue(writer.write(emptyList()))
        assertEquals(listOf(fullyPopulatedSpanProto), readLog())
        assertNoSdkErrors()
    }

    @Test
    fun `the log is the only file the writer creates`() {
        write()
        write()
        assertEquals(listOf(COMPLETED_SPANS_FILE_NAME), partDir().list()?.toList())
    }

    @Test
    fun `nothing is written when no session part is active`() {
        assertFalse(write(directory = null))
        assertFalse(logFile().exists())
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans are ignored once the session part is no longer active`() {
        write()
        activePart = null
        assertFalse(writer.write(listOf(span("aaaaaaaaaaaaaaa9"))))
        assertEquals(listOf(fullyPopulatedSpanProto), readLog())
        assertNoSdkErrors()
    }

    @Test
    fun `empty session ids are supported`() {
        val directory = SessionPartDirectory(timestamp = TIMESTAMP, uuid = UUID)
        createPartDir(directory)
        assertTrue(write(directory))
        assertEquals(listOf(fullyPopulatedSpanProto), readLog(directory))
    }

    @Test
    fun `each session part directory gets its own log`() {
        val other = SessionPartDirectory(
            timestamp = TIMESTAMP + 1,
            uuid = "d3721de2-490a-533b-cacd-36423d8b6aab",
            userSessionId = "cccccccccccccccccccccccccccccccc",
            sessionPartId = "dddddddddddddddddddddddddddddddd",
        )
        createPartDir(other)

        assertTrue(write())
        assertTrue(write(other, listOf(span("aaaaaaaaaaaaaaa9"))))
        assertEquals("aaaaaaaaaaaaaaa1", readLog().single().span_id)
        assertEquals("aaaaaaaaaaaaaaa9", readLog(other).single().span_id)
        assertNoSdkErrors()
    }

    @Test
    fun `missing session part directory is reported and does not throw`() {
        val absent = SessionPartDirectory(timestamp = TIMESTAMP + 2, uuid = UUID)
        assertFalse(write(absent))
        assertFalse(partDir(absent).exists())
        assertWriteFailureTracked()
    }

    @Test
    fun `a session part with no directory is given up on and reported once`() {
        val absent = SessionPartDirectory(timestamp = TIMESTAMP + 2, uuid = UUID)
        repeat(20) {
            assertFalse(write(absent))
        }
        assertWriteFailureTracked()
    }

    @Test
    fun `a file occupying the session part path is reported and left untouched`() {
        val occupied = SessionPartDirectory(timestamp = TIMESTAMP + 3, uuid = UUID)
        val occupyingFile = partDir(occupied).apply { writeText("not a directory") }
        assertFalse(write(occupied))
        assertWriteFailureTracked()
        assertEquals("not a directory", occupyingFile.readText())
    }

    @Test
    fun `a failing session part source is reported and does not throw`() {
        writer = CompletedSpansWriter(target { error("boom") }, errorHandler, rollup)
        assertFalse(writer.write(completed))
        assertEquals(emptyList<String>(), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `a span that cannot be encoded leaves no log on disk`() {
        assertFalse(write(spans = listOf(Span(attributes = ExplodingList()))))
        assertEquals(emptyList<String>(), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `a failed append leaves the spans already logged readable`() {
        assertTrue(write())
        assertFalse(writer.write(listOf(Span(attributes = ExplodingList()))))
        assertEquals(listOf(fullyPopulatedSpanProto), readLog())
        assertWriteFailureTracked()
    }

    @Test
    fun `an append that would exceed the maximum log size is dropped`() {
        writer = boundedWriter()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))
        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))
        assertWriteFailureTracked()
    }

    @Test
    fun `the spans already logged survive a dropped append`() {
        writer = boundedWriter()
        write(spans = listOf(span("aaaaaaaaaaaaaaa1")))
        write(spans = listOf(span("aaaaaaaaaaaaaaa2")))
        write(spans = listOf(span("aaaaaaaaaaaaaaa3")))
        assertEquals(
            listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"),
            readLog().map(SpanProto::span_id),
        )
    }

    @Test
    fun `an append landing exactly on the maximum log size is written`() {
        writer = boundedWriter()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))
        assertEquals(twoSpanBudget, logFile().length())
        assertNoSdkErrors()
    }

    @Test
    fun `a batch is written up to the record cap rather than dropped whole`() {
        writer = recordCappedWriter(maxRecords = 2)

        assertTrue(
            write(
                spans = listOf(
                    span("aaaaaaaaaaaaaaa1"),
                    span("aaaaaaaaaaaaaaa2"),
                    span("aaaaaaaaaaaaaaa3"),
                ),
            ),
        )

        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
        assertWriteFailureTracked()
    }

    @Test
    fun `the record cap counts the spans logged across appends`() {
        writer = recordCappedWriter(maxRecords = 2)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))

        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))

        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
        assertWriteFailureTracked()
    }

    @Test
    fun `the session span is logged past the record cap`() {
        writer = recordCappedWriter(maxRecords = 1)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(spans = listOf(sessionSpan)))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", sessionSpan.spanId), readLog().map(SpanProto::span_id))
        assertNoSdkErrors()
    }

    @Test
    fun `the session span is logged when the spans batched with it pass the record cap`() {
        writer = recordCappedWriter(maxRecords = 2)
        assertTrue(
            write(
                spans = listOf(
                    span("aaaaaaaaaaaaaaa1"),
                    span("aaaaaaaaaaaaaaa2"),
                    span("aaaaaaaaaaaaaaa3"),
                    sessionSpan,
                ),
            ),
        )
        assertEquals(
            listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2", sessionSpan.spanId),
            readLog().map(SpanProto::span_id),
        )
        assertWriteFailureTracked()
    }

    @Test
    fun `a log at the record cap is reported once however many appends are dropped`() {
        writer = recordCappedWriter(maxRecords = 1)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))

        repeat(5) { assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa2")))) }
        assertWriteFailureTracked()
    }

    @Test
    fun `a full log is reported once however many appends are dropped`() {
        writer = boundedWriter()
        write(spans = listOf(span("aaaaaaaaaaaaaaa1")))
        write(spans = listOf(span("aaaaaaaaaaaaaaa2")))

        repeat(5) { assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3")))) }
        assertWriteFailureTracked()
    }

    @Test
    fun `an empty append is a no-op once the log is full`() {
        writer = boundedWriter()
        write(spans = listOf(span("aaaaaaaaaaaaaaa1")))
        write(spans = listOf(span("aaaaaaaaaaaaaaa2")))

        assertTrue(write(spans = emptyList()))
        assertEquals(twoSpanBudget, logFile().length())
        assertNoSdkErrors()
    }

    @Test
    fun `a write after the file is closed appends to it rather than replacing it`() {
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        writer.close()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))

        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
        assertNoSdkErrors()
    }

    @Test
    fun `the size of a reopened file counts the spans written before it was closed`() {
        writer = boundedWriter()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        writer.close()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))
        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))

        assertEquals(twoSpanBudget, logFile().length())
        assertWriteFailureTracked()
    }

    @Test
    fun `the record cap counts the spans logged before the file was closed`() {
        writer = recordCappedWriter(maxRecords = 2)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        writer.close()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))

        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
        assertWriteFailureTracked()
    }

    @Test
    fun `the record cap counts the spans logged before a failed append`() {
        writer = recordCappedWriter(maxRecords = 2)
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertFalse(write(spans = listOf(Span(attributes = ExplodingList()))))
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))

        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
    }

    @Test
    fun `each session part directory gets its own record cap`() {
        val other = SessionPartDirectory(timestamp = TIMESTAMP + 1, uuid = UUID)
        createPartDir(other)
        writer = recordCappedWriter(maxRecords = 1)

        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(other, listOf(span("aaaaaaaaaaaaaaa2"))))

        assertEquals(listOf("aaaaaaaaaaaaaaa1"), readLog().map(SpanProto::span_id))
        assertEquals(listOf("aaaaaaaaaaaaaaa2"), readLog(other).map(SpanProto::span_id))
        assertNoSdkErrors()
    }

    @Test
    fun `closing a writer that has written nothing leaves no file behind`() {
        writer.close()
        assertEquals(emptyList<String>(), partDir().list()?.toList())
        assertNoSdkErrors()
    }

    @Test
    fun `the file is closed once the writer moves on to another session part`() {
        val other = SessionPartDirectory(timestamp = TIMESTAMP + 1, uuid = UUID)
        createPartDir(other)

        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertTrue(write(other, listOf(span("aaaaaaaaaaaaaaa2"))))
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))

        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa3"), readLog().map(SpanProto::span_id))
        assertEquals(listOf("aaaaaaaaaaaaaaa2"), readLog(other).map(SpanProto::span_id))
        assertNoSdkErrors()
    }

    @Test
    fun `a span larger than one record is dropped and the spans round it are kept`() {
        writer = recordBoundedWriter()
        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"), oversized, span("aaaaaaaaaaaaaaa3"))))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa3"), readLog().map(SpanProto::span_id))
        assertWriteFailureTracked()
    }

    @Test
    fun `a span larger than one record is reported once`() {
        writer = recordBoundedWriter()
        repeat(3) {
            assertFalse(write(spans = listOf(oversized)))
        }
        assertFalse(logFile().exists())
        assertWriteFailureTracked()
    }

    @Test
    fun `a batch is written up to the point the log fills rather than dropped whole`() {
        writer = boundedWriter()
        assertTrue(
            write(
                spans = listOf(
                    span("aaaaaaaaaaaaaaa1"),
                    span("aaaaaaaaaaaaaaa2"),
                    span("aaaaaaaaaaaaaaa3"),
                ),
            ),
        )
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
        // one append, so the log ends with one write time where the budget allows for two
        assertEquals(twoSpanBudget - writtenAtSize(clock.now()), logFile().length())
        assertWriteFailureTracked()
    }

    @Test
    fun `every blockage is logged in each session part and the longest keep their samples`() {
        val other = SessionPartDirectory(timestamp = TIMESTAMP + 1, uuid = UUID)
        createPartDir(other)

        listOf(partDirectory, other).forEach { directory ->
            repeat(20) { assertTrue(write(directory, listOf(blockage(it)))) }
            assertTrue(logFile(directory).length() < MAX_PART_FILE_BYTES)
            writer.rollUp()

            val logged = readLog(directory)
            assertEquals(List(20, ::paddedSpanId), logged.map(SpanProto::span_id))
            assertEquals(List(5) { paddedSpanId(15 + it) }, logged.filter { it.events.isNotEmpty() }.map(SpanProto::span_id))
        }
        assertNoSdkErrors()
    }

    @Test
    fun `a log with nothing to remove is rolled up a limited number of times and never replaced`() {
        rule = FakeSpanRollupRule("emb-padded") { it }
        writer = CompletedSpansWriter(target { activePart }, errorHandler, SpanRollup(listOf(rule), errorHandler))
        assertTrue(write(spans = listOf(paddedSpan(paddedSpanId(0), 1024))))
        val original = fileKey()

        repeat(200) { write(spans = listOf(paddedSpan(paddedSpanId(it + 1), 100 * 1024))) }
        assertTrue(logFile().length() > MAX_PART_FILE_BYTES - 101 * 1024)
        val attempts = rule.received.size
        assertTrue("$attempts attempts", attempts in 1..5)

        val large = List(2) { paddedSpan(paddedSpanId(300 + it), BLOCKAGE_BYTES) }
        repeat(5) { assertFalse(write(spans = large)) }
        assertTrue("${rule.received.size} attempts", rule.received.size <= attempts + 1)
        assertEquals(original, fileKey())
        assertWriteFailureTracked()
    }

    @Test
    fun `a failed rollup keeps the log, adds the new span and is not tried again by a small write`() {
        File(partDir(), "$COMPLETED_SPANS_FILE_NAME.tmp/child").mkdirs()
        val blockages = List(10, ::blockage)
        blockages.forEach { assertTrue(write(spans = listOf(it))) }
        assertEquals(1, rule.received.size)

        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa1"))))
        assertEquals(1, rule.received.size)
        assertEquals((blockages + span("aaaaaaaaaaaaaaa1")).map(Span::toProto), readLog())
        assertWriteFailureTracked()
    }

    @Test
    fun `a final rollup keeps the other spans and the time the log was last written`() {
        val writtenAt = clock.now()
        assertTrue(write(spans = List(6) { blockage(it, bytes = 10) } + span("aaaaaaaaaaaaaaa1") + sessionSpan))
        clock.tick(1000)
        writer.rollUp()

        val log = decodeLog()
        assertEquals(listOf(0, 1, 1, 1, 1, 1), log.spans.take(6).map { it.events.size })
        assertEquals(listOf(span("aaaaaaaaaaaaaaa1").toProto(), sessionSpanProto), log.spans.drop(6))
        assertEquals(writtenAt, log.lastWrittenMs)

        writer.rollUp()
        assertEquals(1, rule.received.size)
        assertNoSdkErrors()
    }

    @Test
    fun `spans removed by a rollup no longer count towards the record cap`() {
        rollup = SpanRollup(listOf(FakeSpanRollupRule(BLOCKAGE_NAME) { spans -> spans.map { null } }), errorHandler)
        writer = recordCappedWriter(maxRecords = 2)
        assertTrue(write(spans = listOf(blockage(1, bytes = 10), span("aaaaaaaaaaaaaaa1"))))
        writer.rollUp()

        assertTrue(write(spans = listOf(span("aaaaaaaaaaaaaaa2"))))
        assertFalse(write(spans = listOf(span("aaaaaaaaaaaaaaa3"))))
        assertEquals(listOf("aaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaa2"), readLog().map(SpanProto::span_id))
    }

    @Test
    fun `a corrupt log is not rolled up`() {
        assertTrue(write(spans = List(6) { blockage(it, bytes = 10) }))
        writer.close()
        logFile().appendBytes(byteArrayOf(0x12, 0x01, 0x07))
        val before = logFile().readBytes()

        writer.rollUp()
        assertArrayEquals(before, logFile().readBytes())
        assertEquals(0, rule.received.size)
    }

    private fun fileKey(): Any? =
        Files.readAttributes(logFile().toPath(), BasicFileAttributes::class.java).fileKey()

    private fun recordBoundedWriter(): CompletedSpansWriter {
        val bound = SpanCollection.ADAPTER.encodedSize(SpanCollection(spans = listOf(oversized.toProto()))) - 1L
        return CompletedSpansWriter(target { activePart }, errorHandler, rollup, MAX_PART_FILE_BYTES, bound)
    }

    private fun recordCappedWriter(maxRecords: Int): CompletedSpansWriter =
        CompletedSpansWriter(target { activePart }, errorHandler, rollup, MAX_PART_FILE_BYTES, MAX_RECORD_BYTES, maxRecords)

    private fun boundedWriter(): CompletedSpansWriter =
        CompletedSpansWriter(target { activePart }, errorHandler, rollup, twoSpanBudget)

    private fun target(source: () -> SessionPartDirectory?): SessionPartWriteTarget =
        SessionPartWriteTarget(
            sessionsDir = lazy { sessionsDir },
            clock = clock,
            sessionPartDirectorySource = source,
        )

    private fun createPartDir(directory: SessionPartDirectory): File =
        File(sessionsDir, directory.dirName).apply { mkdirs() }

    private fun partDir(directory: SessionPartDirectory = partDirectory): File =
        File(sessionsDir, directory.dirName)

    private fun logFile(directory: SessionPartDirectory = partDirectory): File =
        File(partDir(directory), COMPLETED_SPANS_FILE_NAME)

    private fun readLog(directory: SessionPartDirectory = partDirectory): List<SpanProto> =
        decodeLog(directory).spans

    private fun decodeLog(directory: SessionPartDirectory = partDirectory): DecodedSpans =
        logFile(directory).source().buffer().use(::readCompletedSpans)

    private fun write(
        directory: SessionPartDirectory? = partDirectory,
        spans: List<Span> = completed,
    ): Boolean {
        activePart = directory
        return writer.write(spans)
    }

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    private fun assertWriteFailureTracked() {
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals("CompletedSpansWriteFail", errorHandler.sdkErrorMessages.single().msg)
    }

    /**
     * A list that fails when it is read, standing in for any input that blows up while the log
     * records are being built.
     */
    private class ExplodingList : List<Attribute> by emptyList() {
        override fun iterator(): Iterator<Attribute> = error("boom")
    }
}
