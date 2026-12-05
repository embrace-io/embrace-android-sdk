package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateChangeLogSpanBuilder
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.StateValidation
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.zip.GZIPOutputStream

/**
 * Measures payload and on-disk byte costs of journal-backed state capture alongside v1's
 * span-per-state representation at 3 and 10 states, writing a summary table to
 * `build/reports/state-capture/state-v2-bytes.txt`.
 */
internal class StateCaptureBytesBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val serializer = EmbraceSerializer()
    private val clock = FakeClock(1_700_000_000_000L)
    private val partId = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    @Test
    fun `measure v2 and v1 byte costs at 3 and 10 states`() {
        val report = StringBuilder()
        report.appendLine("State Capture Byte Measurements (Release JVM)")
        report.appendLine("==============================================")

        for (stateCount in listOf(3, 10)) {
            report.appendLine("\n--- $stateCount states ---")
            measurePersistAfterChanges(stateCount, report)
            measurePartOverhead(stateCount, changesPerState = 0, label = "part_idle", report = report)
            measurePartOverhead(stateCount, changesPerState = 5, label = "part_5_changes_each", report = report)
            measureLogStamp(stateCount, report)
            measureSpanLink(stateCount, report)
        }

        measureFullDeclaredChangeLog(report)

        val reportFile = File("build/reports/state-capture/state-v2-bytes.txt").apply {
            parentFile?.mkdirs()
            writeText(report.toString())
        }
        assertTrue(reportFile.isFile)
    }

    private fun measurePersistAfterChanges(stateCount: Int, report: StringBuilder) {
        val checkpoints = listOf(50, 500, 1500, 5000)
        val sessionsDir = tempFolder.newFolder("persist_v2_$stateCount")
        val dir = SessionPartDirectory(clock.now(), "11111111111111111111111111111111", "usid", partId)
        val partDir = File(sessionsDir, dir.dirName).apply { mkdirs() }
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { dir }
        val writer = StateJournalWriter(target, directWorker(), FakeErrorHandler(true), FakeInternalTelemetryService())
        val journalFile = File(partDir, "state_journal.pb")
        val names = stateNames(stateCount)

        writer.enqueueOpen(
            JournalOpenData(
                processIdentifier = "proc-bench",
                initialSeq = 0L,
                partStartTimeMs = clock.now(),
                initialValues = names.map { StateEntry(it, "init", false) },
                notInSessionCounts = emptyMap(),
            ),
        )

        val v2AppendBytes = mutableMapOf<Int, Long>()
        for (i in 1..5000) {
            val before = journalFile.length()
            val stateName = names[(i - 1) % stateCount]
            writer.enqueueChange(
                JournalChangeData(
                    seq = i.toLong(),
                    timestampMs = clock.now() + i,
                    stateName = stateName,
                    newValue = "val-${i % 10}",
                    isSystem = false,
                    attributes = emptyMap(),
                ),
            )
            if (i in checkpoints) {
                v2AppendBytes[i] = journalFile.length() - before
            }
        }
        writer.closeFile()

        // v1 comparison: rewriting one live state span holding N transition events to disk
        val v1RewriteBytes = mutableMapOf<Int, Long>()
        for (n in checkpoints) {
            val v1Dir = tempFolder.newFolder("persist_v1_${stateCount}_$n")
            val v1Part = File(v1Dir, dir.dirName).apply { mkdirs() }
            val v1Target = SessionPartWriteTarget(lazy { v1Dir }, clock) { dir }
            val events = (1..n).map { idx ->
                SpanEvent(
                    name = "transition",
                    timestampNanos = (clock.now() + idx).millisToNanos(),
                    attributes = listOf(Attribute("emb.state.new_value", "val-${idx % 10}")),
                )
            }
            val span = Span(
                traceId = "11111111111111111111111111111111",
                spanId = "2222222222222222",
                parentSpanId = "0000000000000000",
                name = "emb-state-screen-automatic",
                startTimeNanos = clock.now().millisToNanos(),
                endTimeNanos = null,
                status = Span.Status.UNSET,
                events = events,
                attributes = listOf(
                    Attribute(EmbType.State.key, EmbType.State.value),
                    Attribute("emb.state.initial_value", "init"),
                ),
                links = emptyList(),
            )
            val snapshotsWriter = SpanSnapshotsWriter(v1Target, FakeErrorHandler(true))
            snapshotsWriter.write(listOf(span))
            snapshotsWriter.close()
            v1RewriteBytes[n] = File(v1Part, "span_snapshots.pb").length()
        }

        for (n in checkpoints) {
            val v2 = v2AppendBytes.getValue(n)
            val v1 = v1RewriteBytes.getValue(n)
            report.appendLine("persist_change_after_$n: v2_append_bytes=$v2, v1_rewrite_bytes=$v1")
            assertTrue("v2 append ($v2) should be flat and far smaller than v1 rewrite ($v1) at $n", v2 < v1)
        }
        val delta = v2AppendBytes.getValue(5000) - v2AppendBytes.getValue(50)
        assertTrue("v2 append bytes grew unexpectedly by $delta between 50 and 5000", delta <= 4L)
    }

    private fun measurePartOverhead(
        stateCount: Int,
        changesPerState: Int,
        label: String,
        report: StringBuilder,
    ) {
        val names = stateNames(stateCount)
        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            parentSpanId = "0000000000000000",
            name = "emb-session",
            startTimeNanos = clock.now().millisToNanos(),
            endTimeNanos = (clock.now() + 60_000L).millisToNanos(),
            status = Span.Status.UNSET,
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "proc-bench"),
                Attribute("emb.session_part_id", partId),
                Attribute("emb.user_session_id", "usid"),
            ),
        )

        // v2: write journal, read back, build emb-states span
        val v2SessionsDir = tempFolder.newFolder("${label}_v2_$stateCount")
        val dir = SessionPartDirectory(clock.now(), "11111111111111111111111111111111", "usid", partId)
        val v2PartDir = File(v2SessionsDir, dir.dirName).apply { mkdirs() }
        val v2Target = SessionPartWriteTarget(lazy { v2SessionsDir }, clock) { dir }
        val jw = StateJournalWriter(v2Target, directWorker(), FakeErrorHandler(true), FakeInternalTelemetryService())
        jw.enqueueOpen(
            JournalOpenData(
                processIdentifier = "proc-bench",
                initialSeq = 10L,
                partStartTimeMs = clock.now(),
                initialValues = names.map { StateEntry(it, "init", false) },
                notInSessionCounts = emptyMap(),
            ),
        )
        var seq = 10L
        for (c in 1..changesPerState) {
            for (name in names) {
                seq++
                jw.enqueueChange(JournalChangeData(seq, clock.now() + seq, name, "val-$c", false, emptyMap()))
            }
        }
        jw.enqueueClose(JournalCloseData(seq, 0, null, emptyList()))
        jw.closeFile()
        val v2DiskBytes = File(v2PartDir, "state_journal.pb").length()
        val reconstruction = SessionReconstructionService(lazy { v2SessionsDir }, FakeErrorHandler(true))
        val decoded = (reconstruction.readStateJournal(dir) as StateJournalReadResult.Read).journal
        val v2Span = checkNotNull(StateChangeLogSpanBuilder.build(decoded, sessionSpan))
        val v2Env = sessionEnvelope(listOf(v2Span))
        val (v2Json, v2Gzip) = jsonAndGzipBytes(v2Env, Envelope.sessionEnvelopeSerializer)

        // v1: one span per state
        val v1Spans = names.mapIndexed { idx, name ->
            val events = (1..changesPerState).map { c ->
                SpanEvent(
                    name = "transition",
                    timestampNanos = (clock.now() + c).millisToNanos(),
                    attributes = listOf(Attribute("emb.state.new_value", "val-$c")),
                )
            }
            Span(
                traceId = "1111111111111111111111111111111$idx".take(32),
                spanId = "222222222222222$idx".take(16),
                parentSpanId = "0000000000000000",
                name = "emb-state-$name",
                startTimeNanos = clock.now().millisToNanos(),
                endTimeNanos = (clock.now() + 60_000L).millisToNanos(),
                status = Span.Status.UNSET,
                events = events,
                attributes = listOf(
                    Attribute(EmbType.State.key, EmbType.State.value),
                    Attribute("emb.state.initial_value", "init"),
                    Attribute("emb.state.transition_count", changesPerState.toString()),
                    Attribute("emb.process_identifier", "proc-bench"),
                    Attribute("emb.session_part_id", partId),
                    Attribute("emb.user_session_id", "usid"),
                ),
                links = emptyList(),
            )
        }
        val v1Dir = tempFolder.newFolder("${label}_v1_$stateCount")
        val v1PartDir = File(v1Dir, dir.dirName).apply { mkdirs() }
        val v1Target = SessionPartWriteTarget(lazy { v1Dir }, clock) { dir }
        val cw = CompletedSpansWriter(v1Target, FakeErrorHandler(true))
        cw.write(v1Spans)
        cw.close()
        val v1DiskBytes = File(v1PartDir, "completed_spans.pb").length()
        val (v1Json, v1Gzip) = jsonAndGzipBytes(sessionEnvelope(v1Spans), Envelope.sessionEnvelopeSerializer)

        report.appendLine(
            "$label: v2_disk=$v2DiskBytes v2_json=$v2Json v2_gzip=$v2Gzip | v1_disk=$v1DiskBytes v1_json=$v1Json v1_gzip=$v1Gzip",
        )
    }

    private fun measureLogStamp(stateCount: Int, report: StringBuilder) {
        val names = stateNames(stateCount)
        val entries = names.map { StateEntry(it, "value-$it", false) }
        val packed = StateValidation.buildPackedString(entries)

        val baseLog = Log(timeUnixNano = clock.now().millisToNanos(), severityNumber = 9, severityText = "INFO", body = "msg", attributes = emptyList())
        val v2PackedLog = baseLog.copy(
            attributes = listOf(
                Attribute(StateV2Constants.ATTR_PACKED, packed),
                Attribute(StateV2Constants.ATTR_SEQ, "42"),
            ),
        )
        val v2PlainLog = baseLog.copy(
            attributes = listOf(Attribute(StateV2Constants.ATTR_SEQ, "42")) +
                entries.map { Attribute(it.valueKey, it.value) },
        )
        val v1Log = baseLog.copy(
            attributes = entries.map { Attribute("emb.state.${it.name}", it.value) },
        )

        val (base1Json, _) = jsonAndGzipBytes(logEnvelope(listOf(baseLog)), Envelope.logEnvelopeSerializer)
        val (packed1Json, _) = jsonAndGzipBytes(logEnvelope(listOf(v2PackedLog)), Envelope.logEnvelopeSerializer)
        val (plain1Json, _) = jsonAndGzipBytes(logEnvelope(listOf(v2PlainLog)), Envelope.logEnvelopeSerializer)
        val (v11Json, _) = jsonAndGzipBytes(logEnvelope(listOf(v1Log)), Envelope.logEnvelopeSerializer)

        val (_, base100Gzip) = jsonAndGzipBytes(logEnvelope(List(100) { baseLog }), Envelope.logEnvelopeSerializer)
        val (_, packed100Gzip) = jsonAndGzipBytes(logEnvelope(List(100) { v2PackedLog }), Envelope.logEnvelopeSerializer)
        val (_, plain100Gzip) = jsonAndGzipBytes(logEnvelope(List(100) { v2PlainLog }), Envelope.logEnvelopeSerializer)
        val (_, v1100Gzip) = jsonAndGzipBytes(logEnvelope(List(100) { v1Log }), Envelope.logEnvelopeSerializer)

        report.appendLine(
            "log_stamp_delta_json: v2_packed=${packed1Json - base1Json}, v2_plain=${plain1Json - base1Json}, v1=${v11Json - base1Json}",
        )
        report.appendLine(
            "log_stamp_100batch_delta_gzip: v2_packed=${packed100Gzip - base100Gzip}, " +
                "v2_plain=${plain100Gzip - base100Gzip}, v1=${v1100Gzip - base100Gzip}",
        )
    }

    private fun measureSpanLink(stateCount: Int, report: StringBuilder) {
        val names = stateNames(stateCount)
        val entries = names.map { StateEntry(it, "value-$it", false) }
        val baseSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "op",
            startTimeNanos = clock.now().millisToNanos(),
            endTimeNanos = (clock.now() + 50L).millisToNanos(),
            attributes = emptyList(),
        )
        val linkedSpan = baseSpan.copy(
            attributes = listOf(
                Attribute(StateV2Constants.ATTR_SEQ, "41"),
                Attribute(StateV2Constants.ATTR_END_SEQ, "42"),
            ),
        )
        val verboseSpan = baseSpan.copy(
            attributes = listOf(
                Attribute(StateV2Constants.ATTR_SEQ, "41"),
                Attribute(StateV2Constants.ATTR_END_SEQ, "42"),
            ) + entries.map { Attribute(it.valueKey, it.value) },
        )
        val (baseJson, _) = jsonAndGzipBytes(sessionEnvelope(listOf(baseSpan)), Envelope.sessionEnvelopeSerializer)
        val (linkJson, _) = jsonAndGzipBytes(sessionEnvelope(listOf(linkedSpan)), Envelope.sessionEnvelopeSerializer)
        val (verbJson, _) = jsonAndGzipBytes(sessionEnvelope(listOf(verboseSpan)), Envelope.sessionEnvelopeSerializer)
        report.appendLine("span_delta_json: link=${linkJson - baseJson}, verbose=${verbJson - baseJson}")
    }

    private fun measureFullDeclaredChangeLog(report: StringBuilder) {
        val random = Random(42L)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun randomValue(): String = buildString(100) {
            repeat(100) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
        val dir = SessionPartDirectory(clock.now(), "11111111111111111111111111111111", "usid", partId)
        val sessionsDir = tempFolder.newFolder("full_1200_part")
        val partDir = File(sessionsDir, dir.dirName).apply { mkdirs() }
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { dir }
        val jw = StateJournalWriter(target, directWorker(), FakeErrorHandler(true), FakeInternalTelemetryService())
        jw.enqueueOpen(
            JournalOpenData(
                processIdentifier = "proc-bench",
                initialSeq = 0L,
                partStartTimeMs = clock.now(),
                initialValues = listOf(
                    StateEntry("network", "unknown", false),
                    StateEntry("power", "unknown", false),
                    StateEntry("screen-automatic", "Initializing", true),
                ),
                notInSessionCounts = emptyMap(),
            ),
        )
        var seq = 0L
        repeat(100) {
            seq++
            jw.enqueueChange(JournalChangeData(seq, clock.now() + seq, "network", randomValue(), false, emptyMap()))
            seq++
            jw.enqueueChange(JournalChangeData(seq, clock.now() + seq, "power", randomValue(), false, emptyMap()))
        }
        repeat(1000) {
            seq++
            jw.enqueueChange(JournalChangeData(seq, clock.now() + seq, "screen-automatic", randomValue(), false, emptyMap()))
        }
        jw.enqueueClose(JournalCloseData(seq, 0, null, emptyList()))
        jw.closeFile()

        val diskBytes = File(partDir, "state_journal.pb").length()
        val reconstruction = SessionReconstructionService(lazy { sessionsDir }, FakeErrorHandler(true))
        val decoded = (reconstruction.readStateJournal(dir) as StateJournalReadResult.Read).journal
        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "emb-session",
            startTimeNanos = clock.now().millisToNanos(),
            endTimeNanos = (clock.now() + 60_000L).millisToNanos(),
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "proc-bench"),
                Attribute("emb.session_part_id", partId),
                Attribute("emb.user_session_id", "usid"),
            ),
        )
        val clSpan = checkNotNull(StateChangeLogSpanBuilder.build(decoded, sessionSpan))
        val (jsonBytes, gzipBytes) = jsonAndGzipBytes(sessionEnvelope(listOf(sessionSpan, clSpan)), Envelope.sessionEnvelopeSerializer)
        report.appendLine("\n--- Full 1,200-change part (100 random chars each) ---")
        report.appendLine("full_1200_part: journal_disk=$diskBytes, json=$jsonBytes, gzip=$gzipBytes")
        assertTrue("Full 1,200-change part gzip ($gzipBytes) must be < 3MB", gzipBytes < 3 * 1024 * 1024)
    }

    private fun sessionEnvelope(spans: List<Span>): Envelope<SessionPartPayload> = Envelope(
        resource = EnvelopeResource(),
        metadata = EnvelopeMetadata(),
        version = "0.1.0",
        type = "session",
        data = SessionPartPayload(spans = spans),
    )

    private fun logEnvelope(logs: List<Log>): Envelope<LogPayload> = Envelope(
        resource = EnvelopeResource(),
        metadata = EnvelopeMetadata(),
        version = "0.1.0",
        type = "logs",
        data = LogPayload(logs = logs),
    )

    private fun <T> jsonAndGzipBytes(value: T, serializerObj: kotlinx.serialization.KSerializer<T>): Pair<Int, Int> {
        val jsonOut = ByteArrayOutputStream()
        serializer.toJson(value, serializerObj, jsonOut)
        val raw = jsonOut.toByteArray()
        val gzipOut = ByteArrayOutputStream()
        GZIPOutputStream(gzipOut).use { it.write(raw) }
        return raw.size to gzipOut.size()
    }

    private fun stateNames(count: Int): List<String> = when (count) {
        3 -> listOf("network", "power", "screen-automatic")
        else -> listOf("network", "power", "screen-automatic") + (4..count).map { "state-$it" }
    }

    private fun directWorker(): BackgroundWorker {
        val delegate = Executors.newSingleThreadScheduledExecutor()
        val inline = object : ScheduledExecutorService by delegate {
            override fun submit(task: Runnable): Future<*> {
                task.run()
                return FutureTask(task, Unit).apply { run() }
            }
        }
        return BackgroundWorker(inline)
    }
}
