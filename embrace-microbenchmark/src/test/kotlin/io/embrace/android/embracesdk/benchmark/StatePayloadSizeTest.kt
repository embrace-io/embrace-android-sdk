package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.benchmark.state.BenchmarkPartFolder
import io.embrace.android.embracesdk.benchmark.state.InlineScheduledExecutorService
import io.embrace.android.embracesdk.benchmark.state.StateBenchmarkHarness
import io.embrace.android.embracesdk.benchmark.state.StateVersion
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilder
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import kotlinx.serialization.KSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.random.Random

/**
 * Guards how many bytes state capture adds, at each number of states, in both versions: what v2 writes to the journal and
 * delivers as the change log, what each version adds to a log, the span link, the events v2 replays to an app's exporter, and
 * what v1's state spans cost for the same changes, both delivered and persisted.
 *
 * Every figure is printed, so a run gives the whole set. The clock moves by the same step on every reading, so times differ from
 * one change to the next as they would in an app, which matters to how well they compress, yet are the same on every run; only
 * the compressed figures move a little, as ids are random.
 */
@RunWith(Parameterized::class)
internal class StatePayloadSizeTest(private val stateCount: Int) {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val clock = SteppingClock()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = true)
    private val serializer = EmbraceSerializer()
    private val fixture by lazy { SimpleSessionFixture(useKotlinSdk = true) }
    private val sessionsDir by lazy { tempFolder.newFolder("embrace_sessions") }
    private var folderCount = 0
    private val random = Random(RANDOM_SEED)

    @Test
    fun `state capture adds the expected number of bytes`() {
        val measured = LinkedHashMap<String, Long>()
        PART_CHANGE_COUNTS.forEach { changes ->
            measured.putAll(measureJournalPart(changes))
            measured.putAll(measureStateSpans(changes))
        }
        measured.putAll(measureLogStamps())
        measured.putAll(measureSpanLink())
        measured.putAll(measureReplayEvents())

        val keyed = measured.mapKeys { (name, _) -> key(name) }
        println(
            keyed.entries.joinToString(prefix = "State payload sizes at $stateCount states:\n", separator = "\n") {
                "  ${it.key}: ${it.value}"
            },
        )

        val changed = keyed.filterNot { (name, bytes) -> name.measured(bytes) }
        if (changed.isNotEmpty()) {
            fail(
                changed.entries.joinToString(prefix = "State payload sizes at $stateCount states changed:\n", separator = "\n") {
                    "  ${it.key} was ${it.value}, expected ${EXPECTED[it.key]}"
                } + keyed.entries.joinToString(prefix = "\n\nIf that is expected, update these baselines to:\n", separator = "\n") {
                    """  "${it.key}" to ${it.value}L,"""
                },
            )
        }
    }

    /**
     * The largest change log the three states can produce in a part, each change carrying a value of random text that compresses
     * poorly, still uploads within the payload ceiling once it sits in its part's payload.
     */
    @Test
    fun `the fullest change log three states allow fits the upload ceiling`() {
        assumeTrue(stateCount == FULLEST_PART_STATES)
        val folder = newFolder()
        StateBenchmarkHarness(stateCount, StateVersion.V2, clock).use { harness ->
            val writer = harness.newJournalWriter(folder, inlineWorker())
            writer.handOver(StateJournalRecord.Opening("test-process", 0, clock.now(), emptyList(), emptyMap()))
            var seq = 0L
            FULLEST_PART_LIMITS.forEach { (name, limit) ->
                repeat(limit) {
                    seq++
                    writer.handOver(StateJournalRecord.Change(seq, clock.now(), name, randomText(), false, emptyMap()))
                }
            }
            writer.handOver(StateJournalRecord.Close(seq, 0, emptyList(), null))
            writer.close()
        }
        writePartFiles(folder)

        val reader = SessionReconstructionService(lazy { sessionsDir }, errorHandler, readStateJournals = true)
        val part = checkNotNull(reader.reconstruct(folder.directory))
        val contents = (part.stateJournal as StateJournalRead.Read).contents
        val changeLog = checkNotNull(StateChangeLogBuilder().build(contents, fixture.sessionSpan))
        assertEquals(FULLEST_PART_LIMITS.values.sum(), changeLog.events?.size)

        val base = fixture.envelope
        val payload = base.copy(data = base.data.copy(spans = base.data.spans.orEmpty() + changeLog))
        val compressed = gzippedJson(payload, Envelope.sessionEnvelopeSerializer)
        println("Fullest change log of $stateCount states: ${json(changeLog, Span.serializer())} bytes, payload gzipped $compressed")
        assertTrue("payload of $compressed bytes is over the upload ceiling", compressed < UPLOAD_CEILING_BYTES)
    }

    private fun randomText(): String = String(CharArray(FULLEST_VALUE_LENGTH) { RANDOM_CHARACTERS[random.nextInt(RANDOM_CHARACTERS.length)] })

    /**
     * A part's journal as v2 writes it, from the opening that lists every state to the close, and the change log delivered from
     * it. The part measured is the second, so its opening carries each state's value as a typical part's does.
     */
    private fun measureJournalPart(changes: Int): Map<String, Long> {
        val folder = newFolder()
        val journal = File(folder.dir, JOURNAL_FILE_NAME)
        val journalSizes = StateBenchmarkHarness(stateCount, StateVersion.V2, clock).use { harness ->
            harness.start()
            val writer = harness.newJournalWriter(folder, inlineWorker())
            harness.startPart(writer)
            val opening = size(journal)
            harness.reportChanges(changes)
            val withChanges = size(journal)
            harness.endLastPart()
            writer.close()
            mapOf(
                "journal opening" to opening,
                "journal per change, part of $changes" to (withChanges - opening) / changes,
                "journal close, part of $changes" to size(journal) - withChanges,
                "journal file, part of $changes" to size(journal),
            )
        }
        writePartFiles(folder)

        val reader = SessionReconstructionService(lazy { sessionsDir }, errorHandler, readStateJournals = true)
        val part = checkNotNull(reader.reconstruct(folder.directory))
        val contents = (part.stateJournal as StateJournalRead.Read).contents
        val changeLog = checkNotNull(StateChangeLogBuilder().build(contents, fixture.sessionSpan))
        return journalSizes + mapOf(
            "change log json, part of $changes" to json(changeLog, Span.serializer()),
            "change log json gzipped alone, part of $changes" to gzippedJson(changeLog, Span.serializer()),
            "change log gzipped in payload, part of $changes" to payloadGrowthGzipped(listOf(changeLog)),
        )
    }

    /**
     * v1's spans for the same changes: one span for each state with an event for each change, as delivered and as persisted
     * among the part's completed spans, and the update v1 persists for a running state span once the part holds that many.
     */
    private fun measureStateSpans(changes: Int): Map<String, Long> {
        val folder = newFolder()
        val (update, stateSpans) = StateBenchmarkHarness(stateCount, StateVersion.V1, clock).use { harness ->
            harness.start()
            harness.restartPart()
            harness.reportChanges(changes)
            val update = runningSpanUpdate(harness)
            harness.endLastPart()
            val spans = harness.telemetry.spanRepository.flushOtelSpans()
            check(spans.size == stateCount) { "expected a span for each state but found ${spans.size}" }
            update to spans
        }
        val completedSpansFile = File(folder.dir, COMPLETED_SPANS_FILE_NAME)
        CompletedSpansWriter(folder.target, errorHandler).apply {
            check(write(stateSpans))
            close()
        }
        return mapOf(
            "v1 state spans json, part of $changes" to stateSpans.sumOf { json(it, Span.serializer()) },
            "v1 state spans gzipped in payload, part of $changes" to payloadGrowthGzipped(stateSpans),
            "v1 state spans persisted, part of $changes" to size(completedSpansFile),
            "v1 running span update per change, part of $changes" to update,
        )
    }

    /**
     * What v1 appends to the running-span file when one state's span changes, once the part holds the changes made so far.
     */
    private fun runningSpanUpdate(harness: StateBenchmarkHarness): Long {
        val folder = newFolder()
        val file = File(folder.dir, SPAN_SNAPSHOTS_FILE_NAME)
        val writer = SpanSnapshotsWriter(folder.target, errorHandler)
        check(writer.write(harness.liveSpanSnapshots()))
        val before = size(file)
        check(writer.append(listOf(checkNotNull(harness.stateSpan(0).snapshot())), harness::liveSpanSnapshots))
        writer.close()
        return size(file) - before
    }

    /**
     * What each version adds to a log: v1's attribute for each state and v2's packed stamp on Embrace's copy, and the plain
     * stamp an app's exporter gets on the record instead.
     */
    private fun measureLogStamps(): Map<String, Long> {
        val v1Stamp = StateBenchmarkHarness(stateCount, StateVersion.V1, clock).use { harness ->
            harness.start()
            harness.reportChanges(stateCount)
            emitLog(harness)
            stampGrowth(storedLog(harness), StateAttributeKeys.V1_STEM)
        }
        val exporter = CapturingLogRecordExporter()
        val v2Stamps = StateBenchmarkHarness(stateCount, StateVersion.V2, clock, appLogExporter = exporter).use { harness ->
            harness.start()
            harness.reportChanges(stateCount)
            emitLog(harness)
            val appRecord = exporter.awaitRecords(1).single().toEmbracePayload()
            stampGrowth(storedLog(harness), StateAttributeKeys.STEM) to stampGrowth(appRecord, StateAttributeKeys.STEM)
        }
        return mapOf(
            "v1 state attributes on a log" to v1Stamp,
            "packed stamp on a log" to v2Stamps.first,
            "plain stamp on an app's log record" to v2Stamps.second,
        )
    }

    /**
     * The numbers a span carries to link it to the changes made while it ran.
     */
    private fun measureSpanLink(): Map<String, Long> = StateBenchmarkHarness(stateCount, StateVersion.V2, clock).use { harness ->
        harness.start()
        val span = harness.telemetry.spanService.createSpan(name = SPAN_NAME)
        check(span.start())
        harness.reportChanges(stateCount)
        check(span.stop())
        val payload = harness.telemetry.spanRepository.flushOtelSpans().single { it.name.orEmpty().endsWith(SPAN_NAME) }
        val linkKeys = setOf(StateAttributeKeys.SEQ, StateAttributeKeys.END_SEQ)
        val attributes = payload.attributes.orEmpty()
        check(attributes.count { it.key in linkKeys } == 2) { "span link numbers missing: $attributes" }
        val unlinked = payload.copy(attributes = attributes.filterNot { it.key in linkKeys })
        mapOf("span link attributes" to json(payload, Span.serializer()) - json(unlinked, Span.serializer()))
    }

    /**
     * The events v2 replays to an app's exporter, in the payload's log form, as no OTLP encoder is at hand: the snapshot a part
     * opens with and a change.
     */
    private fun measureReplayEvents(): Map<String, Long> {
        val exporter = CapturingLogRecordExporter()
        val records = StateBenchmarkHarness(stateCount, StateVersion.V2, clock, exporter, replayEvents = true).use { harness ->
            val worker = inlineWorker()
            val first = harness.newJournalWriter(newFolder(), worker)
            harness.start(first)
            val second = harness.newJournalWriter(newFolder(), worker)
            harness.startPart(second)
            harness.reportChanges(REPLAYED_CHANGES)
            harness.endLastPart()
            first.close()
            second.close()
            // the first part's changes are each state's first value, then the second part's snapshot and changes
            exporter.awaitRecords(stateCount + 1 + REPLAYED_CHANGES)
        }
        val snapshots = records.filter { it.eventName == StateAttributeKeys.SNAPSHOT_EVENT_NAME }.map(LogRecordData::toEmbracePayload)
        val changes = records.filter { it.eventName == StateAttributeKeys.CHANGE_EVENT_NAME }.takeLast(REPLAYED_CHANGES)
            .map(LogRecordData::toEmbracePayload)
        assertTrue("expected one snapshot event but found ${snapshots.size}", snapshots.size == 1)
        return mapOf(
            "replay snapshot event json" to json(snapshots.single(), Log.serializer()),
            "replay change event json" to changes.sumOf { json(it, Log.serializer()) } / changes.size,
        )
    }

    private fun emitLog(harness: StateBenchmarkHarness) {
        harness.telemetry.destination.addLog(SchemaType.Log(TelemetryAttributes()), LogSeverity.INFO, LOG_MESSAGE)
    }

    private fun storedLog(harness: StateBenchmarkHarness): Log =
        harness.telemetry.logSink.logsForNextBatch().single { it.body == LOG_MESSAGE }

    private fun stampGrowth(log: Log, stem: String): Long {
        val attributes = log.attributes.orEmpty()
        check(attributes.any { it.key.orEmpty().startsWith(stem) }) { "no $stem attributes on the log: $attributes" }
        val unstamped = log.copy(attributes = attributes.filterNot { it.key.orEmpty().startsWith(stem) })
        return json(log, Log.serializer()) - json(unstamped, Log.serializer())
    }

    /**
     * How much [spans] add to the fixture's whole session payload once it is compressed, as it is delivered.
     */
    private fun payloadGrowthGzipped(spans: List<Span>): Long {
        val base = fixture.envelope
        val grown = base.copy(data = base.data.copy(spans = base.data.spans.orEmpty() + spans))
        return gzippedJson(grown, Envelope.sessionEnvelopeSerializer) - gzippedJson(base, Envelope.sessionEnvelopeSerializer)
    }

    private fun writePartFiles(folder: BenchmarkPartFolder) {
        SessionMetadataWriter(
            target = folder.target,
            metadataSource = { fixture.metadata },
            resourceSource = { fixture.resource },
            envelopeVersion = fixture.envelopeVersion,
            envelopeType = fixture.envelopeType,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(folder.target, errorHandler).apply {
            check(write(fixture.completedSpans + fixture.sessionSpan))
            close()
        }
    }

    private fun <T> json(value: T, strategy: KSerializer<T>): Long = serializer.toJson(value, strategy).toByteArray().size.toLong()

    private fun <T> gzippedJson(value: T, strategy: KSerializer<T>): Long {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { serializer.toJson(value, strategy, it) }
        return bytes.size().toLong()
    }

    private fun newFolder(): BenchmarkPartFolder = BenchmarkPartFolder(sessionsDir, clock, folderCount++)

    private fun inlineWorker(): BackgroundWorker = BackgroundWorker(InlineScheduledExecutorService())

    private fun key(name: String): String = "$stateCount states $name"

    private fun size(file: File): Long {
        assertTrue("${file.name} was not written", file.isFile)
        return file.length()
    }

    private infix fun String.measured(bytes: Long): Boolean {
        val expected = EXPECTED[this] ?: return false
        // compressed sizes move with the random ids; everything else is the same on every run
        val tolerance = if (GZIPPED in this) {
            maxOf(expected * 3 / 100, MIN_GZIPPED_TOLERANCE_BYTES)
        } else {
            maxOf(expected / 100, MIN_TOLERANCE_BYTES)
        }
        return abs(bytes - expected) <= tolerance
    }

    /**
     * Moves on by a fixed step each time it is read.
     */
    private class SteppingClock : Clock {
        private var time = START_TIME_MS

        override fun now(): Long {
            time += STEP_MS
            return time
        }
    }

    /**
     * Keeps what it is given, as an app's exporter would receive it, for a test thread to read once the SDK's export thread has
     * handed it over.
     */
    private class CapturingLogRecordExporter : LogRecordExporter {
        private val records = CopyOnWriteArrayList<LogRecordData>()

        override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode {
            records.addAll(telemetry)
            return OperationResultCode.Success
        }

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

        fun awaitRecords(count: Int): List<LogRecordData> {
            val deadline = System.currentTimeMillis() + EXPORT_WAIT_MS
            while (records.size < count && System.currentTimeMillis() < deadline) {
                Thread.sleep(EXPORT_POLL_MS)
            }
            check(records.size == count) { "expected $count records exported but got ${records.size}" }
            return records.toList()
        }
    }

    companion object {

        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun parameters(): List<Int> = listOf(3, 10)

        private const val START_TIME_MS = 1_726_739_283_136L
        private const val STEP_MS = 1_337L
        private const val MIN_TOLERANCE_BYTES = 2L
        private const val MIN_GZIPPED_TOLERANCE_BYTES = 32L
        private const val GZIPPED = "gzipped"
        private const val EXPORT_WAIT_MS = 5_000L
        private const val EXPORT_POLL_MS = 10L
        private const val REPLAYED_CHANGES = 20
        private const val LOG_MESSAGE = "checkout finished"
        private const val SPAN_NAME = "checkout"
        private const val JOURNAL_FILE_NAME = "state_journal.pb"
        private const val COMPLETED_SPANS_FILE_NAME = "completed_spans.pb"
        private const val SPAN_SNAPSHOTS_FILE_NAME = "span_snapshots.pb"
        private val PART_CHANGE_COUNTS = listOf(50, 500)
        private const val FULLEST_PART_STATES = 3
        private val FULLEST_PART_LIMITS = mapOf("network" to 100, "power" to 100, "screen-automatic" to 1_000)
        private const val FULLEST_VALUE_LENGTH = 100
        private const val UPLOAD_CEILING_BYTES = 3L * 1024 * 1024
        private const val RANDOM_SEED = 7L
        private const val RANDOM_CHARACTERS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"

        private val EXPECTED = mapOf(
            "3 states journal opening" to 100L,
            "3 states journal per change, part of 50" to 32L,
            "3 states journal close, part of 50" to 6L,
            "3 states journal file, part of 50" to 1751L,
            "3 states change log json, part of 50" to 9499L,
            "3 states change log json gzipped alone, part of 50" to 921L,
            "3 states change log gzipped in payload, part of 50" to 754L,
            "3 states v1 state spans json, part of 50" to 8212L,
            "3 states v1 state spans gzipped in payload, part of 50" to 763L,
            "3 states v1 state spans persisted, part of 50" to 3920L,
            "3 states v1 running span update per change, part of 50" to 1078L,
            "3 states journal per change, part of 500" to 33L,
            "3 states journal close, part of 500" to 7L,
            "3 states journal file, part of 500" to 17034L,
            "3 states change log json, part of 500" to 89178L,
            "3 states change log json gzipped alone, part of 500" to 5460L,
            "3 states change log gzipped in payload, part of 500" to 5683L,
            "3 states v1 state spans json, part of 500" to 63040L,
            "3 states v1 state spans gzipped in payload, part of 500" to 3642L,
            "3 states v1 state spans persisted, part of 500" to 28598L,
            "3 states v1 running span update per change, part of 500" to 8879L,
            "3 states v1 state attributes on a log" to 145L,
            "3 states packed stamp on a log" to 136L,
            "3 states plain stamp on an app's log record" to 215L,
            "3 states span link attributes" to 84L,
            "3 states replay snapshot event json" to 509L,
            "3 states replay change event json" to 492L,

            "10 states journal opening" to 243L,
            "10 states journal per change, part of 50" to 31L,
            "10 states journal close, part of 50" to 6L,
            "10 states journal file, part of 50" to 1837L,
            "10 states change log json, part of 50" to 9898L,
            "10 states change log json gzipped alone, part of 50" to 954L,
            "10 states change log gzipped in payload, part of 50" to 795L,
            "10 states v1 state spans json, part of 50" to 13165L,
            "10 states v1 state spans gzipped in payload, part of 50" to 1160L,
            "10 states v1 state spans persisted, part of 50" to 6654L,
            "10 states v1 running span update per change, part of 50" to 453L,
            "10 states journal per change, part of 500" to 32L,
            "10 states journal close, part of 500" to 7L,
            "10 states journal file, part of 500" to 16489L,
            "10 states change log json, part of 500" to 88946L,
            "10 states change log json gzipped alone, part of 500" to 4865L,
            "10 states change log gzipped in payload, part of 500" to 5090L,
            "10 states v1 state spans json, part of 500" to 68052L,
            "10 states v1 state spans gzipped in payload, part of 500" to 3595L,
            "10 states v1 state spans persisted, part of 500" to 31391L,
            "10 states v1 running span update per change, part of 500" to 2794L,
            "10 states v1 state attributes on a log" to 468L,
            "10 states packed stamp on a log" to 250L,
            "10 states plain stamp on an app's log record" to 609L,
            "10 states span link attributes" to 86L,
            "10 states replay snapshot event json" to 903L,
            "10 states replay change event json" to 492L,
        )
    }
}
