package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.ChangeLogBuilder
import io.embrace.android.embracesdk.internal.state.journal.ChangeRecord
import io.embrace.android.embracesdk.internal.state.journal.CloseRecord
import io.embrace.android.embracesdk.internal.state.journal.JournalCodec
import io.embrace.android.embracesdk.internal.state.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.OpenRecord
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * Measures, in bytes, what ordered state capture writes and sends at 3 and 10 states, beside the span-per-state design it
 * replaces. The figures go to `build/reports/state-capture/sizes.tsv`.
 */
internal class StateCaptureSizeTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val serializer = EmbraceSerializer()

    private fun states(count: Int): List<String> = (0 until count).map { "state-$it" }

    private fun values(count: Int): List<Pair<String, StateValue>> =
        states(count).mapIndexed { i, name -> name to StateValue.of("value-of-$i", generated = i == 0) }

    @Test
    fun `persisting one change costs the same however many came before it`() {
        val stateCount = 3
        CHANGE_COUNTS.forEach { n ->
            val journalRecord = JournalCodec.encode(ChangeRecord(n.toLong(), 1_000L + n, "state-1", StateValue.of("wifi"), emptyList()))
            val v1Snapshot = v1StateSpanSnapshotBytes(n)
            record("persist a change after $n changes", stateCount, journalRecord.size.toLong(), v1Snapshot)
        }
        val first = JournalCodec.encode(ChangeRecord(50, 1000, "state-1", StateValue.of("wifi"), emptyList())).size
        val last = JournalCodec.encode(ChangeRecord(5000, 1000, "state-1", StateValue.of("wifi"), emptyList())).size
        // only the width of the sequence number differs
        assertTrue(last - first <= 2)
    }

    @Test
    fun `a part change writes one opening and one close however many states there are`() {
        listOf(3, 10).forEach { stateCount ->
            val open = JournalCodec.encode(OpenRecord(40, 1000, values(stateCount), emptyList())).size
            val close = JournalCodec.encode(CloseRecord(40, 0, emptyList(), null)).size
            val v1 = v1StateSpanSnapshotBytesForStates(stateCount)
            record("part change, no state changed", stateCount, (open + close).toLong(), v1)
        }
    }

    @Test
    fun `stamping a log with the packed form and the plain form`() {
        listOf(3, 10).forEach { stateCount ->
            val v = values(stateCount)
            val packed = listOf(
                Attribute(StateAttributes.PACKED, io.embrace.android.embracesdk.internal.state.StatePacked.pack(v)),
                Attribute(StateAttributes.SEQ, "42"),
            )
            val plain = v.flatMap { (name, value) ->
                listOfNotNull(
                    Attribute(StateAttributes.VALUE_PREFIX + name, value.text),
                    if (value.generated) Attribute(StateAttributes.VALUE_TYPE_PREFIX + name, "system") else null,
                )
            } + Attribute(StateAttributes.SEQ, "42")
            val v1 = v.flatMap { (name, value) ->
                listOfNotNull(
                    Attribute("emb.state.$name", value.text),
                    if (value.generated) Attribute("emb.state.$name.value_type", "system") else null,
                )
            }
            record("log stamp for Embrace (packed), JSON", stateCount, json(packed), json(v1))
            record("log stamp for an app's exporter (plain), JSON", stateCount, json(plain), json(v1))
        }
    }

    @Test
    fun `the fullest change log the declared limits allow fits under the upload limit`() {
        // the three states v1 has list at most 100 + 100 + 1000 changes in a part
        val random = Random(42)
        val limits = listOf("network" to 100, "power" to 100, "screen-automatic" to 1000)
        val file = File(tempFolder.root, "journal")
        var seq = 3L
        val out = ByteArrayOutputStream()
        out.write(JournalCodec.HEADER)
        out.write(
            JournalCodec.encode(
                OpenRecord(seq, 1000, limits.map { it.first to StateValue.of(randomText(random)) }, emptyList()),
            ),
        )
        limits.forEach { (name, limit) ->
            repeat(limit) {
                seq++
                out.write(JournalCodec.encode(ChangeRecord(seq, 1000 + seq, name, StateValue.of(randomText(random)), emptyList())))
            }
        }
        out.write(JournalCodec.encode(CloseRecord(seq, 0, emptyList(), null)))
        file.writeBytes(out.toByteArray())
        val journal = (JournalReader(FakeErrorHandler()).read(file) as JournalReadResult.Read).journal
        assertEquals(1200, journal.changes.size)
        val changeLog = checkNotNull(ChangeLogBuilder.build(journal, sessionSpan()))
        val envelope = Envelope(data = SessionPartPayload(spans = listOf(sessionSpan(), changeLog)))
        val rawJson = serializer.toJson(envelope, Envelope.sessionEnvelopeSerializer)
        val gzipped = gzip(rawJson.toByteArray())
        record("fullest change log, 1200 changes of 100 random characters, gzip", 3, gzipped.toLong(), null)
        record("fullest change log, 1200 changes of 100 random characters, JSON", 3, rawJson.length.toLong(), null)
        assertTrue("compressed size $gzipped is not under 3 MB", gzipped < UPLOAD_LIMIT_BYTES)
    }

    @Test
    fun `a change adds one event and an idle state one attribute to the change log`() {
        listOf(3, 10).forEach { stateCount ->
            val empty = changeLogJson(stateCount, 0)
            val withOne = changeLogJson(stateCount, 1)
            record("change log, no change", stateCount, empty, null)
            record("change log, one change added", stateCount, withOne - empty, null)
        }
        val three = changeLogJson(3, 0)
        val four = changeLogJson(4, 0)
        record("change log, one idle state added", 4, four - three, null)
    }

    private fun changeLogJson(stateCount: Int, changes: Int): Long {
        val file = File(tempFolder.root, "log-$stateCount-$changes")
        val out = ByteArrayOutputStream()
        out.write(JournalCodec.HEADER)
        out.write(JournalCodec.encode(OpenRecord(10, 1000, values(stateCount), emptyList())))
        repeat(changes) { out.write(JournalCodec.encode(ChangeRecord(11L + it, 2000, "state-1", StateValue.of("next"), emptyList()))) }
        out.write(JournalCodec.encode(CloseRecord(10L + changes, 0, emptyList(), null)))
        file.writeBytes(out.toByteArray())
        val journal = (JournalReader(FakeErrorHandler()).read(file) as JournalReadResult.Read).journal
        return serializer.toJson(checkNotNull(ChangeLogBuilder.build(journal, sessionSpan())), Span.serializer()).length.toLong()
    }

    /**
     * What the span-per-state design writes for one change of a state that has [events] changes so far: the whole span again.
     */
    private fun v1StateSpanSnapshotBytes(events: Int): Long = writeSnapshots(listOf(v1StateSpan("state-1", events)))

    private fun v1StateSpanSnapshotBytesForStates(states: Int): Long =
        writeSnapshots(states(states).map { v1StateSpan(it, 0) })

    private fun writeSnapshots(spans: List<Span>): Long {
        val sessionsDir = tempFolder.newFolder()
        val directory = SessionPartDirectory(1000, "uuid", "user", "part")
        File(sessionsDir, directory.dirName).mkdirs()
        val target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { directory }
        SpanSnapshotsWriter(target, FakeErrorHandler()).write(spans)
        return File(File(sessionsDir, directory.dirName), "span_snapshots.pb").length()
    }

    private fun v1StateSpan(name: String, events: Int): Span = Span(
        traceId = "0123456789abcdef0123456789abcdef",
        spanId = "0123456789abcdef",
        parentSpanId = "0000000000000000",
        name = "emb-state-$name",
        startTimeNanos = 1_000_000_000,
        status = Span.Status.UNSET,
        attributes = listOf(
            Attribute("emb.type", "state"),
            Attribute("emb.state.initial_value", "value"),
            Attribute("emb.process_identifier", "0123456789abcdef"),
            Attribute("emb.session_part_id", "0123456789ABCDEF0123456789ABCDEF"),
            Attribute("emb.user_session_id", "0123456789ABCDEF0123456789ABCDEF"),
            Attribute("emb.state.transition_count", events.toString()),
        ),
        events = (0 until events).map {
            SpanEvent("transition", 1_000_000_000L + it, listOf(Attribute("emb.state.new_value", "wifi")))
        },
    )

    private fun sessionSpan() = Span(
        traceId = "0123456789abcdef0123456789abcdef",
        spanId = "0123456789abcdef",
        name = "emb-session",
        startTimeNanos = 1_000_000_000,
        endTimeNanos = 9_000_000_000,
        attributes = listOf(
            Attribute("emb.session_part_id", "0123456789ABCDEF0123456789ABCDEF"),
            Attribute("emb.process_identifier", "0123456789abcdef"),
            Attribute("emb.user_session_id", "0123456789ABCDEF0123456789ABCDEF"),
        ),
    )

    private fun randomText(random: Random): String = (0 until 100).map { 'a' + random.nextInt(26) }.joinToString("")

    private fun json(attrs: List<Attribute>): Long =
        serializer.toJson(attrs, kotlinx.serialization.builtins.ListSerializer(Attribute.serializer())).length.toLong()

    private fun gzip(bytes: ByteArray): Int {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.size()
    }

    private fun record(what: String, states: Int, v2: Long, v1: Long?) {
        synchronized(rows) {
            rows.add(listOf(what, states.toString(), v2.toString(), v1?.toString() ?: "-").joinToString("\t"))
        }
    }

    companion object {
        private val CHANGE_COUNTS = listOf(50, 500, 1500, 5000)
        private const val UPLOAD_LIMIT_BYTES = 3 * 1024 * 1024
        private val rows = mutableListOf<String>()

        @JvmStatic
        @AfterClass
        fun writeReport() {
            val dir = File("build/reports/state-capture").apply { mkdirs() }
            val text = (listOf("measurement\tstates\tbytes, ordered capture\tbytes, span per state") + rows).joinToString("\n")
            File(dir, "sizes.tsv").writeText(text)
            println(text)
        }
    }
}
