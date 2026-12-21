package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSpanRollupRule
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class SpanSnapshotsWriterTest {

    private companion object {
        private const val SPAN_SNAPSHOTS_FILE_NAME = "span_snapshots.pb"
        private const val TIMESTAMP = 1726739283136L
        private const val UUID = "c2610cd1-389f-422a-bfbc-25312c7a599a"
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val SESSION_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        private val partDirectory = SessionPartDirectory(
            timestamp = TIMESTAMP,
            uuid = UUID,
            userSessionId = USER_SESSION_ID,
            sessionPartId = SESSION_PART_ID,
        )

        private val snapshots = listOf(fullyPopulatedSpan, inFlightSpan)

        private fun snapshot(spanId: String, name: String) =
            inFlightSpan.copy(spanId = spanId, name = name)
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val first = snapshot("aaaaaaaaaaaaaaa1", "emb-first")
    private val second = snapshot("aaaaaaaaaaaaaaa2", "emb-second")
    private val third = snapshot("aaaaaaaaaaaaaaa3", "emb-third")

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var writer: SpanSnapshotsWriter

    @Volatile
    private var activePart: SessionPartDirectory? = partDirectory

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions")
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        activePart = partDirectory
        writer = SpanSnapshotsWriter(target { activePart }, errorHandler)
        createPartDir(partDirectory)
    }

    @Test
    fun `the span snapshots are written into the session part directory`() {
        assertTrue(write())
        assertTrue(snapshotsFile().isFile)
        assertNoSdkErrors()
    }

    @Test
    fun `every span field is persisted`() {
        write()

        val decoded = readSnapshots()
        assertEquals(persisted(fullyPopulatedSpanSnapshotsProto), decoded)
        assertEquals(fullyPopulatedSpanProto, decoded.spans.first())
    }

    @Test
    fun `span order is preserved`() {
        val spans = listOf("first", "second", "third").mapIndexed { index, name ->
            fullyPopulatedSpan.copy(spanId = "aaaaaaaaaaaaaaa$index", name = name)
        }
        assertTrue(write(span = spans))
        assertEquals(listOf("first", "second", "third"), readSnapshots().spans.map { it.name })
    }

    @Test
    fun `an in-flight span keeps its null end time`() {
        write()

        val decoded = readSnapshots().spans
        assertEquals(fullyPopulatedSpan.endTimeNanos, decoded.first().end_time_unix_nano)
        assertNull(decoded.last().end_time_unix_nano)
    }

    @Test
    fun `the format version is persisted even when nothing else is populated`() {
        assertTrue(write(span = listOf(Span())))
        val decoded = readSnapshots()
        assertEquals(FORMAT_VERSION, decoded.format_version)
        assertEquals(listOf(SpanProto()), decoded.spans)
    }

    @Test
    fun `an empty list of spans is still written`() {
        assertTrue(write(span = emptyList()))
        assertEquals(persisted(SpanCollection(format_version = FORMAT_VERSION)), readSnapshots())
        assertNoSdkErrors()
    }

    @Test
    fun `an empty list replaces spans that were previously in flight`() {
        write()
        assertTrue(writer.write(emptyList()))
        assertEquals(emptyList<SpanProto>(), readSnapshots().spans)
        assertNoSdkErrors()
    }

    @Test
    fun `the span snapshots are overwritten as spans change`() {
        write()
        val updated = listOf(
            inFlightSpan.copy(
                attributes = listOf(Attribute(key = "http.response.status_code", data = "200")),
            ),
        )
        assertTrue(writer.write(updated))
        assertEquals(updated.map(Span::toProto), readSnapshots().spans)
        assertEquals(listOf(SPAN_SNAPSHOTS_FILE_NAME), partDir().list()?.toList())
        assertNoSdkErrors()
    }

    @Test
    fun `nothing is written when no session part is active`() {
        assertFalse(write(directory = null))
        assertFalse(snapshotsFile().exists())
        assertNoSdkErrors()
    }

    @Test
    fun `span changes are ignored once the session part is no longer active`() {
        write()
        activePart = null
        assertFalse(writer.write(listOf(fullyPopulatedSpan.copy(name = "other"))))
        assertEquals("emb-session", readSnapshots().spans.first().name)
        assertNoSdkErrors()
    }

    @Test
    fun `empty session ids are supported`() {
        val directory = SessionPartDirectory(timestamp = TIMESTAMP, uuid = UUID)
        createPartDir(directory)
        assertTrue(write(directory))
        assertEquals(persisted(fullyPopulatedSpanSnapshotsProto), readSnapshots(directory))
    }

    @Test
    fun `each session part directory gets its own span snapshots`() {
        val other = SessionPartDirectory(
            timestamp = TIMESTAMP + 1,
            uuid = "d3721de2-490a-533b-cacd-36423d8b6aab",
            userSessionId = "cccccccccccccccccccccccccccccccc",
            sessionPartId = "dddddddddddddddddddddddddddddddd",
        )
        createPartDir(other)

        assertTrue(write())
        assertTrue(write(other, listOf(fullyPopulatedSpan.copy(spanId = "aaaaaaaaaaaaaaa9"))))
        assertEquals("aaaaaaaaaaaaaaa1", readSnapshots().spans.first().span_id)
        assertEquals("aaaaaaaaaaaaaaa9", readSnapshots(other).spans.single().span_id)
        assertNoSdkErrors()
    }

    @Test
    fun `no temporary files are left behind`() {
        write()
        writer.write(snapshots)
        assertEquals(listOf(SPAN_SNAPSHOTS_FILE_NAME), partDir().list()?.toList())
    }

    @Test
    fun `a stale temporary file is reclaimed by the next write`() {
        File(partDir(), "$SPAN_SNAPSHOTS_FILE_NAME.tmp").writeText("torn write")
        assertTrue(write())
        assertEquals(persisted(fullyPopulatedSpanSnapshotsProto), readSnapshots())
        assertEquals(listOf(SPAN_SNAPSHOTS_FILE_NAME), partDir().list()?.toList())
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
        writer = SpanSnapshotsWriter(target { error("boom") }, errorHandler)
        assertFalse(writer.write(snapshots))
        assertEquals(emptyList<String>(), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `failure building the span snapshots leaves no files on disk`() {
        assertFalse(write(span = listOf(Span(attributes = ExplodingList()))))
        assertEquals(emptyList<String>(), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `a failed overwrite leaves the previous span snapshots intact`() {
        assertTrue(write())
        assertFalse(writer.write(listOf(Span(attributes = ExplodingList()))))
        assertEquals(persisted(fullyPopulatedSpanSnapshotsProto), readSnapshots())
        assertEquals(listOf(SPAN_SNAPSHOTS_FILE_NAME), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `a span too large for the log is dropped and the spans before it are kept`() {
        val oversized = paddedSpan(paddedSpanId(0), MAX_PART_FILE_BYTES.toInt() + 1)
        assertTrue(write(span = listOf(first, oversized, second)))
        assertEquals(protos(first), readSnapshots().spans)
        assertEquals(listOf(SPAN_SNAPSHOTS_FILE_NAME), partDir().list()?.toList())
        assertWriteFailureTracked()
    }

    @Test
    fun `a span larger than one record is dropped and the spans round it are kept`() {
        val oversized = paddedSpan(paddedSpanId(0), padding = 4096)
        writer = writerWith(maxRecordBytes = justUnder(oversized))
        assertTrue(write(span = listOf(first, oversized, second)))
        assertEquals(protos(first, second), readSnapshots().spans)
        assertWriteFailureTracked()
    }

    @Test
    fun `an append adds to the file rather than replacing it`() {
        assertTrue(write(span = listOf(first)))
        clock.tick(1000)
        assertTrue(append(listOf(second)))
        assertEquals(protos(first, second), loggedRecords())
        assertEquals(protos(first, second), latestSnapshots())
        assertEquals(clock.now(), readSnapshots().written_at_ms)
        assertNoSdkErrors()
    }

    @Test
    fun `an append supersedes the record already recorded for a span`() {
        assertTrue(write(span = listOf(first, second)))
        val updated = first.copy(name = "renamed")
        assertTrue(append(listOf(updated)))

        assertEquals(protos(first, second, updated), loggedRecords())
        assertEquals(protos(updated, second), latestSnapshots())
        assertNoSdkErrors()
    }

    @Test
    fun `appending nothing leaves the file untouched`() {
        assertTrue(write(span = listOf(first)))
        assertTrue(writer.append(emptyList()) { error("live spans read for an empty append") })
        assertEquals(protos(first), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `an append with no records yet rolls up the live spans`() {
        assertTrue(append(listOf(second), live = listOf(first, second)))
        assertEquals(protos(first, second), loggedRecords())
        assertEquals(FORMAT_VERSION, readSnapshots().format_version)
        assertNoSdkErrors()
    }

    @Test
    fun `the file is rolled up once it would hold more snapshots than the limit allows`() {
        writer = writerWith(maxRecords = 3)
        assertTrue(write(span = listOf(first, second)))
        assertTrue(append(listOf(third), live = listOf(first, second, third)))
        assertEquals(protos(first, second, third), loggedRecords())

        val updated = first.copy(name = "renamed")
        clock.tick(1000)
        assertTrue(append(listOf(updated), live = listOf(updated, second, third)))
        assertEquals(protos(updated, second, third), loggedRecords())
        assertEquals(protos(updated, second, third), latestSnapshots())
        assertEquals(clock.now(), readSnapshots().written_at_ms)
        assertNoSdkErrors()
    }

    @Test
    fun `the file is appended to again after a rollup`() {
        writer = writerWith(maxRecords = 4)
        assertTrue(write(span = listOf(first, second)))
        val renamedFirst = first.copy(name = "renamed first")
        val renamedSecond = second.copy(name = "renamed second")
        assertTrue(append(listOf(renamedFirst)))
        assertTrue(append(listOf(renamedSecond)))
        assertEquals(protos(first, second, renamedFirst, renamedSecond), loggedRecords())

        val rolledUp = listOf(first.copy(name = "rolled up"), renamedSecond)
        assertTrue(append(listOf(rolledUp.first()), live = rolledUp))
        assertEquals(rolledUp.map(Span::toProto), loggedRecords())

        val appended = renamedSecond.copy(name = "appended")
        assertTrue(append(listOf(appended)))
        assertEquals((rolledUp + appended).map(Span::toProto), loggedRecords())
        assertEquals(protos(rolledUp.first(), appended), latestSnapshots())
        assertNoSdkErrors()
    }

    @Test
    fun `the live spans are only read when the file is rolled up`() {
        writer = writerWith(maxRecords = 3)
        assertTrue(write(span = listOf(first, second)))

        var reads = 0
        val live = {
            reads++
            listOf(first, second)
        }
        assertTrue(writer.append(listOf(first), live))
        assertEquals(0, reads)
        assertTrue(writer.append(listOf(first), live))
        assertEquals(1, reads)
    }

    @Test
    fun `the file stays within the record limit as spans keep changing`() {
        writer = writerWith(maxRecords = 4)
        assertTrue(write(span = listOf(first, second)))

        var live = listOf(first, second)
        repeat(50) { index ->
            val changed = live[index % 2].copy(name = "change $index")
            live = live.map { if (it.spanId == changed.spanId) changed else it }
            assertTrue(append(listOf(changed), live = live))
            assertTrue(loggedRecords().size <= 4)
        }
        assertEquals(live.map(Span::toProto), latestSnapshots())
        assertNoSdkErrors()
    }

    @Test
    fun `an append that would overflow the part file rolls the file up`() {
        val rolledUp = listOf(first, second)
        val updated = first.copy(name = "renamed")
        writer = writerWith(maxBytes = rollupSize(rolledUp) + appendSize(listOf(updated)) - 1)

        assertTrue(write(span = rolledUp))
        assertTrue(append(listOf(updated), live = listOf(updated, second)))
        assertEquals(protos(updated, second), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `small changes to a large set of live spans do not roll the file up`() {
        val large = largeLiveSpans()
        assertTrue(write(span = large))
        assertTrue(snapshotsFile().length() > ROLLUP_THRESHOLD_BYTES)

        repeat(10) { index ->
            val changed = first.copy(name = "change $index")
            assertTrue(writer.append(listOf(changed)) { error("rolled up after a small change") })
        }
        assertEquals(large.size + 10, loggedRecords().size)
        assertNoSdkErrors()
    }

    @Test
    fun `a large set of live spans is rolled up again once the file has grown enough`() {
        val large = largeLiveSpans()
        assertTrue(write(span = large))

        assertTrue(append(large.take(1), live = large))
        assertEquals(large.size + 1, loggedRecords().size)
        assertTrue(append(large.take(1), live = large))
        assertEquals(large.map(Span::toProto), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `superseded records are removed once the file passes the rollup threshold`() {
        val changing = largeLiveSpans().first()
        assertTrue(write(span = listOf(changing)))
        repeat(8) {
            assertTrue(append(listOf(changing)))
        }
        assertEquals(9, loggedRecords().size)

        val updated = changing.copy(name = "renamed")
        assertTrue(append(listOf(updated)))
        assertEquals(protos(updated), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `an append rolls up into the session part that is now active`() {
        val other = SessionPartDirectory(timestamp = TIMESTAMP + 4, uuid = UUID)
        createPartDir(other)
        assertTrue(write(span = listOf(first)))

        assertTrue(append(listOf(second), live = listOf(second), directory = other))
        assertEquals(protos(first), loggedRecords())
        assertEquals(protos(second), loggedRecords(other))
        assertNoSdkErrors()
    }

    @Test
    fun `nothing is appended once the session part is no longer active`() {
        assertTrue(write(span = listOf(first)))
        assertFalse(append(listOf(second), directory = null))
        assertEquals(protos(first), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `the next append rolls up once the log has been closed`() {
        assertTrue(write(span = listOf(first)))
        writer.close()
        assertTrue(append(listOf(second), live = listOf(first, second)))
        assertEquals(protos(first, second), loggedRecords())
        assertNoSdkErrors()
    }

    @Test
    fun `an oversized span is dropped from an append and reported once`() {
        val oversized = paddedSpan(paddedSpanId(0), padding = 4096)
        writer = writerWith(maxRecordBytes = justUnder(oversized))
        assertTrue(write(span = listOf(first)))
        repeat(3) {
            assertFalse(append(listOf(oversized)))
        }
        assertEquals(protos(first), loggedRecords())
        assertWriteFailureTracked()
    }

    @Test
    fun `an append to a session part directory that has gone is reported`() {
        assertTrue(write(span = listOf(first)))
        partDir().deleteRecursively()
        assertFalse(append(listOf(second)))
        assertWriteFailureTracked()
    }

    @Test
    fun `a final rollup applies to the latest state of each span`() {
        val rule = FakeSpanRollupRule("emb-first") { spans -> spans.map { it.copy(attributes = emptyList()) } }
        val changed = first.copy(parentSpanId = "aaaaaaaaaaaaaaa9")
        assertTrue(write(span = listOf(first, second)))
        assertTrue(append(listOf(changed)))
        val writtenAt = clock.now()
        clock.tick(1000)

        writer.rollUp(SpanRollup(listOf(rule), errorHandler))
        assertEquals(listOf(listOf(changed)), rule.received)
        assertEquals(protos(changed.copy(attributes = emptyList()), second), loggedRecords())
        assertEquals(writtenAt, readSnapshots().written_at_ms)
        assertNoSdkErrors()
    }

    @Test
    fun `a final rollup that changes nothing leaves the file as it was`() {
        assertTrue(write(span = listOf(first)))
        assertTrue(append(listOf(first)))

        writer.rollUp(SpanRollup(listOf(FakeSpanRollupRule("emb-first") { it }), errorHandler))
        assertEquals(protos(first, first), loggedRecords())
        assertNoSdkErrors()
    }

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

    private fun snapshotsFile(directory: SessionPartDirectory = partDirectory): File =
        File(partDir(directory), SPAN_SNAPSHOTS_FILE_NAME)

    private fun readSnapshots(directory: SessionPartDirectory = partDirectory): SpanCollection =
        snapshotsFile(directory).inputStream().use(SpanCollection.ADAPTER::decode)

    private fun write(
        directory: SessionPartDirectory? = partDirectory,
        span: List<Span> = snapshots,
    ): Boolean {
        activePart = directory
        return writer.write(span)
    }

    /** Spans that together take the file past the rollup threshold, at about 9MB. */
    private fun largeLiveSpans(): List<Span> =
        List(10) { paddedSpan(paddedSpanId(it), padding = 900 * 1024) }

    private fun justUnder(span: Span): Long =
        SpanCollection.ADAPTER.encodedSize(SpanCollection(spans = listOf(span.toProto()))).toLong() - 1

    private fun writerWith(
        maxBytes: Long = MAX_PART_FILE_BYTES,
        maxRecordBytes: Long = MAX_RECORD_BYTES,
        maxRecords: Int = MAX_PERSISTED_SPANS,
    ): SpanSnapshotsWriter =
        SpanSnapshotsWriter(target { activePart }, errorHandler, maxBytes, maxRecordBytes, maxRecords)

    private fun append(
        spans: List<Span>,
        live: List<Span> = spans,
        directory: SessionPartDirectory? = partDirectory,
    ): Boolean {
        activePart = directory
        return writer.append(spans) { live }
    }

    private fun loggedRecords(directory: SessionPartDirectory = partDirectory): List<SpanProto> =
        readSnapshots(directory).spans

    /** The latest state of each span the log holds, as reconstruction reads it back. */
    private fun latestSnapshots(directory: SessionPartDirectory = partDirectory): List<SpanProto> =
        snapshotsFile(directory).source().buffer().use { readSpanSnapshots(it).spans }

    private fun protos(vararg spans: Span): List<SpanProto> = spans.map(Span::toProto)

    private fun rollupSize(spans: List<Span>): Long = SpanCollection.ADAPTER.encodedSize(
        persisted(SpanCollection(format_version = FORMAT_VERSION, spans = spans.map(Span::toProto))),
    ).toLong()

    private fun appendSize(spans: List<Span>): Long =
        SpanCollection.ADAPTER.encodedSize(persisted(SpanCollection(spans = spans.map(Span::toProto)))).toLong()

    /** [collection] as the writer persists it: ending with the time it was written. */
    private fun persisted(collection: SpanCollection): SpanCollection =
        collection.copy(written_at_ms = clock.now())

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    private fun assertWriteFailureTracked() {
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals("SpanSnapshotsWriteFail", errorHandler.sdkErrorMessages.single().msg)
    }

    /**
     * A list that fails when it is read, standing in for any input that blows up while the span
     * snapshots are being built.
     */
    private class ExplodingList : List<Attribute> by emptyList() {
        override fun iterator(): Iterator<Attribute> = error("boom")
    }
}
