package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.benchmark.TelemetryDestinationHarness
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SessionPartStateToken
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.buildSpanSnapshots
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilderImpl
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReader
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * Measures in bytes what recording state costs on disk and in a payload, with state changes journaled and, beside
 * it, with one span per state, the SDK's earlier way of recording state. Bytes depend on no device.
 *
 * Each figure is printed as `name states=<count> bytes=<bytes>`.
 */
@RunWith(Parameterized::class)
internal class StateJournalSizeTest(private val stateCount: Int) {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val errorHandler = FailingErrorHandler()
    private val serializer = TestPlatformSerializer()

    @Test
    fun `a change adds one record whose size does not depend on how many came before`() {
        val journaled = journaledHarness()
        val journal = File(journaled.lastPartDir(), JOURNAL_FILE)
        report("journal.opening_record", journal.length() - VERSION_BYTES)

        var made = 0
        val recordBytes = CHECKPOINTS.associateWith { checkpoint ->
            while (made < checkpoint) {
                journaled.change(made, TEXTS[made++ % TEXTS.size])
            }
            val before = journal.length()
            journaled.change(made, TEXTS[made++ % TEXTS.size])
            (journal.length() - before).also { report("journal.persist.after_$checkpoint", it) }
        }
        // a later record is longer only by the bytes its number and its own length take
        assertTrue(recordBytes.toString(), recordBytes.getValue(5_000) - recordBytes.getValue(50) <= NUMBER_WIDTH_GROWTH)

        // before the journal, each state's running span was written again whole, with every change it holds
        val spans = SpanPerState(stateCount)
        made = 0
        CHECKPOINTS.forEach { checkpoint ->
            while (made < checkpoint) {
                spans.change(made, TEXTS[made++ % TEXTS.size])
            }
            report("spans.persist.after_$checkpoint", SpanCollection.ADAPTER.encode(buildSpanSnapshots(spans.runningSpans())).size.toLong())
        }
    }

    @Test
    fun `a change of part writes one record that closes a part and one that opens the next`() {
        val journaled = journaledHarness()
        val first = File(journaled.lastPartDir(), JOURNAL_FILE)
        val opened = first.length()
        journaled.changePart(journaled.prepareJournal())
        report("journal.part_change.close_record", first.length() - opened)
        report("journal.part_change.opening_record", File(journaled.lastPartDir(), JOURNAL_FILE).length() - VERSION_BYTES)
    }

    @Test
    fun `the stamp a log carries to embrace stays a single attribute at any number of states`() {
        val journaled = journaledHarness()
        val log = SchemaType.Log(TelemetryAttributes())
        val withJournal = TelemetryDestinationHarness(useKotlinSdk = true, stateSnapshots = journaled.recorder)
        withJournal.destination.addLog(log, LogSeverity.INFO, "message")
        val stamped = withJournal.logSink.logsForNextBatch().single()

        val states = (0 until stateCount).associate { "emb.state.state-$it" to "initial" }
        val withSpans = TelemetryDestinationHarness(useKotlinSdk = true, eventMetadataProvider = { states })
        withSpans.destination.addLog(log, LogSeverity.INFO, "message")
        val withAttributeEach = withSpans.logSink.logsForNextBatch().single()

        val withNoState = TelemetryDestinationHarness(useKotlinSdk = true)
        withNoState.destination.addLog(log, LogSeverity.INFO, "message")
        val bare = withNoState.logSink.logsForNextBatch().single()

        assertEquals(bare.attributes.orEmpty().size + 2, stamped.attributes.orEmpty().size)
        report("journal.log", json(stamped) - json(bare))
        report("spans.log", json(withAttributeEach) - json(bare))
    }

    @Test
    fun `a delivered part lists its changes in one span`() {
        val journaled = journaledHarness()
        val spans = SpanPerState(stateCount)
        repeat(CHANGES_OF_EACH_STATE * stateCount) {
            journaled.change(it, TEXTS[it])
            spans.change(it, TEXTS[it])
        }
        val partDir = journaled.lastPartDir()
        journaled.endPart()
        report("journal.part_file", File(partDir, JOURNAL_FILE).length())
        val contents = (StateJournalReader(errorHandler).read(partDir) as StateJournalReadResult.Read).contents
        val changeLog = checkNotNull(StateChangeLogBuilderImpl().build(contents, sessionSpan()))
        assertEquals(CHANGES_OF_EACH_STATE * stateCount, changeLog.events?.size)
        val asJournal = serializer.toJson(listOf(changeLog), ListSerializer(Span.serializer()))
        val asSpans = serializer.toJson(spans.endedSpans(), ListSerializer(Span.serializer()))

        report("journal.delivered", asJournal.toByteArray().size.toLong())
        report("journal.delivered.compressed", gzip(asJournal))
        report("spans.delivered", asSpans.toByteArray().size.toLong())
        report("spans.delivered.compressed", gzip(asSpans))
    }

    private fun journaledHarness(): StateJournalHarness = StateJournalHarness(
        stateCount = stateCount,
        sessionsDir = tempFolder.newFolder(),
        journalExecutor = BlockingScheduledExecutorService(blockingMode = false),
        telemetry = NoTelemetry(),
        errorHandler = errorHandler,
    ).apply {
        declareStates()
        changePart(prepareJournal())
    }

    private fun json(log: Log): Long = serializer.toJson(log, Log.serializer()).toByteArray().size.toLong()

    private fun gzip(json: String): Long {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(json.toByteArray()) }
        return compressed.size().toLong()
    }

    private fun report(name: String, bytes: Long) {
        println("$name states=$stateCount bytes=$bytes")
    }

    private fun sessionSpan() = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaaaaa1",
        name = "emb-session",
        startTimeNanos = StateJournalHarness.START_MS * 1_000_000,
        endTimeNanos = (StateJournalHarness.START_MS + 60_000) * 1_000_000,
        attributes = listOf(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.session_part_id", "8CB4C22C53FEAE50D94E97B2A94E6B1E"),
        ),
    )

    /**
     * State as the SDK recorded it before changes were journaled: one span per state, with one event per
     * change.
     */
    private class SpanPerState(private val stateCount: Int) {
        private val harness = TelemetryDestinationHarness(useKotlinSdk = true)
        private var timeMs = StateJournalHarness.START_MS
        private val tokens: List<SessionPartStateToken<String>> = List(stateCount) { index ->
            harness.destination.startSessionPartStateCapture(BenchmarkState("initial", "state-$index"))
        }

        fun change(index: Int, text: String) {
            tokens[index % stateCount].update(text, ++timeMs)
        }

        fun runningSpans(): List<Span> = harness.spanRepository.getActiveEmbraceSpans().mapNotNull { it.snapshot() }

        fun endedSpans(): List<Span> {
            tokens.forEach { it.end() }
            return harness.spanRepository.flushOtelSpans()
        }
    }

    internal companion object {
        const val JOURNAL_FILE = "state_journal.pb"
        const val VERSION_BYTES = 2L
        const val NUMBER_WIDTH_GROWTH = 4L
        const val CHANGES_OF_EACH_STATE = 5
        val CHECKPOINTS = listOf(50, 500, 1_500, 5_000)
        val TEXTS = Array(8_192) { "value-${(it % 9_000) + 1_000}" }

        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun stateCounts(): List<Array<Any>> = listOf(arrayOf(3), arrayOf(10))
    }
}
