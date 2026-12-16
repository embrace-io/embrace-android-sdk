package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class ThreadBlockagePersistenceTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var partDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var rollup: SpanRollup
    private lateinit var completedSpans: CompletedSpansWriter
    private lateinit var spanSnapshots: SpanSnapshotsWriter
    private lateinit var reconstructionService: SessionReconstructionService

    @Before
    fun setUp() {
        val sessionsDir = tempFolder.newFolder("embrace_sessions")
        partDir = File(sessionsDir, partDirectory.dirName).apply { mkdirs() }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        rollup = SpanRollup(listOf(ThreadBlockageRollupRule(MAX_INTERVALS)), errorHandler)
        val target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { partDirectory }
        completedSpans = CompletedSpansWriter(target, errorHandler, rollup)
        spanSnapshots = SpanSnapshotsWriter(target, errorHandler)
        reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler)
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata() },
            resourceSource = { EnvelopeResource() },
            envelopeVersion = "0.1.0",
            envelopeType = "spans",
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
    }

    @Test
    fun `the longest blockages reach disk when a part holds the most it can`() {
        // each blockage is longer than the last, so capture would have kept the samples of every one
        repeat(MAX_BLOCKAGES) { index ->
            assertTrue(completedSpans.write(listOf(blockage(index))))
            assertTrue(completedSpansFile().length() <= MAX_FILE_BYTES)
        }
        val ordinary = Span(spanId = "ordinary", name = "ordinary", startTimeNanos = 0, endTimeNanos = 1)
        val session = Span(
            spanId = "session",
            name = "emb-session",
            attributes = listOf(Attribute("emb.type", "ux.session"), Attribute("padding", "x".repeat(900 * 1024))),
        )
        assertTrue(completedSpans.write(listOf(ordinary)))
        assertTrue(completedSpans.write(listOf(session)))
        assertTrue(completedSpansFile().length() <= MAX_FILE_BYTES)

        // what a process that died before the part ended leaves behind
        val beforeSeal = readPart().spans.orEmpty()
        assertEquals(MAX_BLOCKAGES + 2, beforeSeal.size)
        assertEquals(List(MAX_INTERVALS) { SAMPLE_COUNT }, beforeSeal.sampleCounts().takeLast(MAX_INTERVALS))

        completedSpans.rollUp()
        val sealed = readPart().spans.orEmpty()
        assertEquals(MAX_BLOCKAGES + 2, sealed.size)
        val expected = List(MAX_BLOCKAGES - MAX_INTERVALS) { 0 } + List(MAX_INTERVALS) { SAMPLE_COUNT }
        assertEquals(expected, sealed.sampleCounts())
        assertEquals(ordinary.spanId, sealed[MAX_BLOCKAGES].spanId)
        assertEquals(session.attributes, sealed[MAX_BLOCKAGES + 1].attributes)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a blockage larger than a record can be is not written`() {
        assertFalse(completedSpans.write(listOf(blockage(0, frameCount = 200))))
        assertTrue(completedSpans.write(listOf(blockage(1))))

        assertEquals(listOf("1"), readPart().spans?.map { it.spanId })
        assertEquals(listOf(SdkErrorType.CompletedSpansWriteFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `samples on excess blockages in the files are removed by the rollup before delivery`() {
        // the files are too small to be rolled up during the part, and the process dies before the rollup at the end of it
        val completed = List(7) { blockage(it, frameCount = 1) }
        // ranked by its last sample, so it is the shortest
        val unfinished = blockage(7, frameCount = 1).copy(endTimeNanos = null)
        assertTrue(completedSpans.write(completed))
        assertTrue(spanSnapshots.write(listOf(unfinished)))

        val persisted = readPart()
        assertEquals(List(7) { SAMPLE_COUNT }, persisted.spans.orEmpty().sampleCounts())
        assertEquals(listOf(SAMPLE_COUNT), persisted.spanSnapshots.orEmpty().sampleCounts())

        val delivered = rollup.rollup(persisted, complete = true)
        assertEquals(listOf(0, 0, 80, 80, 80, 80, 80), delivered.spans.orEmpty().sampleCounts())
        assertEquals(listOf(0), delivered.spanSnapshots.orEmpty().sampleCounts())
        assertEquals(persisted.spans?.map { it.endTimeNanos }, delivered.spans?.map { it.endTimeNanos })
        assertEquals(
            listOf("1", "1", "0", "0", "0", "0", "0"),
            delivered.spans?.map { span -> span.attributes?.single { it.key == EmbAnrAttributes.INTERVAL_CODE }?.data },
        )
    }

    private fun readPart(): SessionPartPayload = checkNotNull(reconstructionService.reconstruct(partDirectory)).envelope.data

    private fun completedSpansFile() = File(partDir, "completed_spans.pb")

    private fun List<Span>.sampleCounts(): List<Int> =
        filter { it.name == BLOCKAGE_NAME }.map { it.events.orEmpty().size }

    // longer than every blockage with a lower index, with a different stacktrace in each sample
    private fun blockage(index: Int, frameCount: Int = 150): Span {
        val startNanos = index * 1_000_000_000_000L
        return Span(
            traceId = "trace",
            spanId = index.toString(),
            name = BLOCKAGE_NAME,
            startTimeNanos = startNanos,
            endTimeNanos = startNanos + (SAMPLE_COUNT + index + 1) * 100_000_000L,
            status = Span.Status.Unset,
            events = List(SAMPLE_COUNT) { sample ->
                val frame = "com.example.blockage$index.sample$sample.Frame".padEnd(FRAME_LENGTH, 'x')
                SpanEvent(
                    name = "perf.thread_blockage_sample",
                    timestampNanos = startNanos + (sample + 1) * 100_000_000L,
                    attributes = listOf(
                        Attribute("emb.type", "perf.thread_blockage_sample"),
                        Attribute(ExceptionAttributes.EXCEPTION_STACKTRACE, List(frameCount) { frame }.joinToString("\n")),
                    ),
                )
            },
            attributes = listOf(
                Attribute("emb.type", "perf.thread_blockage"),
                Attribute(EmbAnrAttributes.INTERVAL_CODE, "0"),
            ),
        )
    }

    private companion object {
        private const val BLOCKAGE_NAME = "emb-thread-blockage"
        private const val MAX_INTERVALS = 5
        private const val MAX_BLOCKAGES = 100
        private const val SAMPLE_COUNT = 80
        private const val FRAME_LENGTH = 75
        private const val MAX_FILE_BYTES = 12L * 1024 * 1024

        private val partDirectory = SessionPartDirectory(
            timestamp = 1726739283136L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
    }
}
