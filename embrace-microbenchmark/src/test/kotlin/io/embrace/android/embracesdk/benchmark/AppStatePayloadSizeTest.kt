@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.buildCompletedSpans
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.GZIPOutputStream

/**
 * Measures how many bytes recorded state costs, the new way and the old way, and writes each table under
 * `build/reports/app-state/`. It asserts only that each measurement measured what it names.
 */
internal class AppStatePayloadSizeTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val serializer = EmbraceSerializer()
    private val reportDir = File("build/reports/app-state").apply { mkdirs() }

    private fun report(name: String, header: String, rows: List<String>) {
        val text = (listOf(header) + rows).joinToString("\n", postfix = "\n")
        File(reportDir, name).writeText(text)
        println("== $name\n$text")
    }

    private fun jsonBytes(envelope: Envelope<SessionPartPayload>): Int {
        val out = ByteArrayOutputStream()
        serializer.toJson(envelope, Envelope.sessionEnvelopeSerializer, out)
        return out.size()
    }

    private fun gzipBytes(envelope: Envelope<SessionPartPayload>): Int {
        val out = ByteArrayOutputStream()
        val gzip = GZIPOutputStream(out)
        serializer.toJson(envelope, Envelope.sessionEnvelopeSerializer, gzip)
        gzip.close()
        return out.size()
    }

    private fun spanJsonBytes(span: Span): Int = serializer.toJson(span, Span.serializer()).toByteArray().size

    @Test
    fun `a_bytes appended or rewritten when one more change is stored`() {
        val rows = mutableListOf<String>()
        listOf(3, 10).forEach { states ->
            listOf(0, 49, 499, 999, 1_999, 4_999, 9_999).forEach { made ->
                rows.add("$states\t$made\t${journalGrowth(states, made)}\t${oldRewrite(states, made)}")
            }
        }
        report(
            "a-persist-one-more-change.tsv",
            "states\tchanges_already_made\tnew_journal_growth_bytes\told_state_span_rewritten_bytes",
            rows,
        )
    }

    /**
     * How much the journal file grows by when the change after [made] others is appended.
     */
    private fun journalGrowth(states: Int, made: Int): Long {
        val dir = tempFolder.newFolder()
        StateRig(StateMode.NEW_UNCAPPED, states, WorkerKind.INLINE, dir).use { rig ->
            rig.resetState()
            val writer = rig.newWriter()
            writer.append(
                JournalRecord.Open(
                    rig.clock.now(),
                    0,
                    List(states) { JournalValue("state-$it", "initial", false) },
                    emptyList(),
                ),
            )
            fun change(n: Int) = JournalRecord.Change(
                seq = n + 1L,
                timeMs = rig.clock.now(),
                name = "state-${n % states}",
                value = if (n % 2 == 0) StateRig.VALUE_A else StateRig.VALUE_B,
                generated = false,
                attributes = emptyList(),
            )
            repeat(made) { writer.append(change(it)) }
            val before = rig.journalBytes().size
            writer.append(change(made))
            return (rig.journalBytes().size - before).toLong()
        }
    }

    /**
     * The bytes the old way writes to persist the change after [made] others: the changed state's span, whole.
     */
    private fun oldRewrite(states: Int, made: Int): Long {
        val dir = tempFolder.newFolder()
        StateRig(StateMode.OLD, states, WorkerKind.INLINE, dir).use { rig ->
            rig.resetState()
            val partDir = rig.newPartDirectory()
            repeat(made) { rig.change() }
            rig.change()
            val snapshot = checkNotNull(rig.stateSpan(rig.lastChanged).snapshot())
            assertEquals((made + 1 + states - 1) / states, snapshot.events.orEmpty().size)
            check(SpanSnapshotsWriter(rig.target(), rig.errorHandler).write(listOf(snapshot)))
            return partDir.listFiles().orEmpty().single().length()
        }
    }

    @Test
    fun `b_what state adds to a session part`() {
        val rows = mutableListOf<String>()
        listOf(3, 10).forEach { states ->
            listOf(0, 5, 20, 100).forEach { each ->
                val line = StringBuilder("$states\t$each")
                listOf(StateMode.NEW, StateMode.OLD).forEach { mode ->
                    val fixture = StatePartFixture(mode, states, each, tempFolder.newFolder())
                    val json = jsonBytes(fixture.envelope) - jsonBytes(fixture.baseEnvelope)
                    val gzip = gzipBytes(fixture.envelope) - gzipBytes(fixture.baseEnvelope)
                    val disk = fixture.journalBytes?.size ?: fixture.stateSpanFileBytes()
                    line.append("\t$json\t$gzip\t$disk")
                    if (mode.isNew) {
                        assertEquals(states * each, checkNotNull(fixture.changeLog).events.orEmpty().size)
                    } else {
                        assertEquals(states, fixture.stateSpans.size)
                    }
                }
                rows.add(line.toString())
            }
        }
        report(
            "b-session-part-payload.tsv",
            "states\tchanges_each\tnew_json\tnew_gzip\tnew_disk\told_json\told_gzip\told_disk",
            rows,
        )
    }

    @Test
    fun `c_what the stamp adds to a log`() {
        val baseline = logBytes(StateMode.NEW, 0)
        val rows = mutableListOf("0\t-\t$baseline\t0\t0\t-")
        listOf(3, 10).forEach { states ->
            val new = logBytes(StateMode.NEW, states)
            val old = logBytes(StateMode.OLD, states)
            val snapshotKeys = newSnapshot(states)
            rows.add("$states\tnew\t$new\t${new - baseline}\t${snapshotKeys.first}\t${snapshotKeys.second}")
            rows.add("$states\told\t$old\t${old - baseline}\t${oldAttributeBytes(states)}\t-")
        }
        report(
            "c-log-stamp.tsv",
            "states\tway\tembrace_payload_log_json_bytes\tadded_to_embrace_payload_json\t" +
                "app_exporter_attribute_bytes_key_plus_value\tnew_embrace_only_packed_plus_seq_key_plus_value",
            rows,
        )
    }

    private fun logBytes(mode: StateMode, states: Int): Int {
        StateRig(mode, states, WorkerKind.INLINE, tempFolder.newFolder(), recordLogs = true).use { rig ->
            rig.resetState()
            rig.changeEach(1)
            rig.harness.destination.addLog(
                io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log(
                    io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes(),
                ),
                io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity.INFO,
                "user reached the checkout screen",
            )
            val log = rig.harness.logSink.logsForNextBatch().single()
            return serializer.toJson(log, Log.serializer()).toByteArray().size
        }
    }

    /**
     * For the new way: key plus value bytes of what an app's exporter gets, and of what Embrace's payload gets.
     */
    private fun newSnapshot(states: Int): Pair<Int, Int> {
        StateRig(StateMode.NEW, states, WorkerKind.INLINE, tempFolder.newFolder()).use { rig ->
            rig.resetState()
            rig.changeEach(1)
            val snapshot = rig.recorder.current()
            var app = (AppStateKeys.SEQ.length + snapshot.seq.toString().length)
            snapshot.writeValues(start = true) { key, value -> app += key.length + value.length }
            val embrace = AppStateKeys.PACKED.length + snapshot.packed.length +
                AppStateKeys.SEQ.length + snapshot.seqAsText.length
            return app to embrace
        }
    }

    private fun oldAttributeBytes(states: Int): Int {
        StateRig(StateMode.OLD, states, WorkerKind.INLINE, tempFolder.newFolder()).use { rig ->
            rig.resetState()
            rig.changeEach(1)
            return rig.dataSources.sumOf { source ->
                source.currentStateAttributes().entries.sumOf { it.key.length + it.value.toString().length }
            }
        }
    }

    @Test
    fun `d_what the link adds to a span`() {
        val span = SimpleSessionFixture(1, 5, true).completedSpans.single()
        val without = spanJsonBytes(span)
        val withoutProto = SpanCollection.ADAPTER.encode(buildCompletedSpans(listOf(span))).size
        val rows = mutableListOf<String>()
        listOf(7L to 7L, 500L to 507L, 5_000L to 5_012L, 12_345L to 12_399L).forEach { (start, end) ->
            val one = span.copy(attributes = span.attributes.orEmpty() + Attribute(AppStateKeys.SEQ, start.toString()))
            val two = one.copy(attributes = one.attributes.orEmpty() + Attribute(AppStateKeys.END_SEQ, end.toString()))
            rows.add(
                "$start\t$end\t${spanJsonBytes(one) - without}\t${spanJsonBytes(two) - without}\t" +
                    "${protoBytes(one) - withoutProto}\t${protoBytes(two) - withoutProto}",
            )
        }
        report(
            "d-span-link.tsv",
            "start_seq\tend_seq\tone_number_json\ttwo_numbers_json\tone_number_proto\ttwo_numbers_proto",
            rows,
        )
    }

    private fun protoBytes(span: Span): Int = SpanCollection.ADAPTER.encode(buildCompletedSpans(listOf(span))).size

    @Test
    fun `e_the fullest change log the limits allow`() {
        val random = Random(42)
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val fixture = StatePartFixture(
            StateMode.NEW,
            stateCount = STATES,
            changesPerState = PER_STATE,
            scratch = tempFolder.newFolder(),
            valueFor = { _, _ -> String(CharArray(100) { alphabet[random.nextInt(alphabet.length)] }) },
        )
        val log = checkNotNull(fixture.changeLog)
        assertEquals(STATES * PER_STATE, log.events.orEmpty().size)
        val json = spanJsonBytes(log)
        val gzip = ByteArrayOutputStream().also {
            GZIPOutputStream(it).apply {
                write(serializer.toJson(log, Span.serializer()).toByteArray())
                close()
            }
        }.size()
        report(
            "e-fullest-change-log.tsv",
            "states\tchanges_each\tchanges\tvalue_chars\tjson_bytes\tgzip_bytes\tjournal_bytes",
            listOf("$STATES\t$PER_STATE\t${STATES * PER_STATE}\t100\t$json\t$gzip\t${fixture.journalBytes?.size}"),
        )
    }

    private companion object {
        const val STATES = 12
        const val PER_STATE = 100
    }
}
