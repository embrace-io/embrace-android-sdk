package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalResult
import io.embrace.android.embracesdk.internal.session.persistence.buildChangeLogSpan
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPOutputStream

/**
 * Measures what recording state adds to a session part, in bytes: the change log span as the SDK serializes a payload span, its
 * compressed size, the journal's size on disk, and what the numbers and stamps on events and logs add. The tables are written as
 * tab separated files under `build/reports/app-state/` and printed.
 *
 * Nothing here asserts a size except [the fullest change log the declared limits allow is under the upload limit]. The other tests
 * measure and record. Compressed sizes depend on the spacing of timestamps, which is fixed here, so every run gives the same figures.
 */
internal class AppStatePayloadSizeTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val serializer = EmbraceSerializer()
    private var partCount = 0

    @Test
    fun `state adds bytes to a session part for each state and each change`() {
        val rows = listOf(1 to 0, 3 to 0, 10 to 0, 20 to 0, 10 to 5, 10 to 20, 10 to 50, 10 to 100).map { (states, changesEach) ->
            val part = recordPart(states = states, limit = 100) { recorded ->
                repeat(changesEach) { recorded.changeEveryState() }
            }
            listOf(states, changesEach, part.json, part.gzip, part.disk)
        }
        report("payload-size", listOf("states", "changes_each", "json_bytes", "gzip_bytes", "journal_disk_bytes"), rows)
    }

    @Test
    fun `a journal at its global limit is measured full and with changes made past it`() {
        val rows = listOf(10_000, 11_000).map { made ->
            val part = recordPart(states = 10, limit = 5_000) { recorded ->
                repeat(made / 10) { recorded.changeEveryState() }
            }
            val dropped = part.span.attributeValue(StateNames.DROPPED_CHANGES) ?: "0"
            listOf(made, part.span.events.orEmpty().size, dropped, part.json, part.gzip, part.disk)
        }
        report(
            "journal-ceiling",
            listOf("changes_made", "changes_listed", "dropped_changes", "json_bytes", "gzip_bytes", "journal_disk_bytes"),
            rows,
        )
        assertEquals(10_000, rows[0][1])
        assertEquals(10_000, rows[1][1])
    }

    @Test
    fun `one more change appends the same bytes to the journal however many came before`() {
        val appended = CHANGES_BEFORE.map { before ->
            val dir = newPartDir()
            val clock = SteppingClock()
            val recorder = StateRecorder(clock)
            val states = DeclaredStates(recorder, clock, count = 1, limit = 20_000)
            states.setInitialValues()
            val journal = DirectJournal(dir)
            recorder.beginJournal(journal, clock.now())
            repeat(before) { states.alternate(0, it) }
            val sizeBefore = journal.bytesOnDisk()
            states.alternate(0, before)
            val sizeAfter = journal.bytesOnDisk()
            journal.close()
            sizeAfter - sizeBefore
        }
        report(
            "change-append",
            listOf("changes_before", "bytes_appended"),
            CHANGES_BEFORE.zip(appended) { before, bytes -> listOf(before, bytes) },
        )

        // the size of a record does change a little with the width of its number, which is a varint, and not with anything else
        val withShortNumbers = appended.take(2)
        val withLongNumbers = appended.drop(2)
        assertEquals("bytes appended for changes numbered up to 127", 1, withShortNumbers.toSet().size)
        assertEquals("bytes appended for changes numbered above 127", 1, withLongNumbers.toSet().size)
    }

    @Test
    fun `the number on each event of the change log adds bytes to every event`() {
        val rows = listOf(100, 1_000, 10_000).map { events ->
            val part = recordPart(states = 10, limit = 5_000) { recorded ->
                repeat(events / 10) { recorded.changeEveryState() }
            }
            val without = part.span.copy(
                events = part.span.events.orEmpty().map { event ->
                    event.copy(attributes = event.attributes.orEmpty().filterNot { it.key == StateNames.SEQ })
                },
            )
            val withoutBytes = serializeSpan(without)
            val eventCount = part.span.events.orEmpty().size
            listOf(
                eventCount,
                (part.json - withoutBytes.json).toDouble() / eventCount,
                (part.gzip - withoutBytes.gzip).toDouble() / eventCount,
            )
        }
        report("change-number", listOf("events", "json_bytes_per_event", "gzip_bytes_per_event"), rows)
    }

    @Test
    fun `the stamp on a log adds bytes in each form`() {
        val rows = listOf(1, 3, 10, 20).map { states ->
            val snapshot = StateSnapshot.of(
                seq = 40L + states,
                entries = (0 until states).map { benchmarkStateName(it) to StateValue.of("value-$it") },
            )
            val packed = listOf(Attribute(StateNames.PACKED, snapshot.packed), Attribute(StateNames.SEQ, snapshot.seq.toString()))
            val plain = listOf(Attribute(StateNames.SEQ, snapshot.seq.toString())) +
                snapshot.plain.map { (key, value) -> Attribute(key, value) }
            val packedAdds = stampAdds(packed)
            val plainAdds = stampAdds(plain)
            listOf(
                states,
                packedAdds.json, packedAdds.gzipOne, packedAdds.gzipBatchPerLog,
                plainAdds.json, plainAdds.gzipOne, plainAdds.gzipBatchPerLog,
            )
        }
        report(
            "log-stamp",
            listOf(
                "states",
                "packed_json", "packed_gzip_1_log", "packed_gzip_batch_of_100_per_log",
                "plain_json", "plain_gzip_1_log", "plain_gzip_batch_of_100_per_log",
            ),
            rows,
        )
    }

    @Test
    fun `the fullest change log the declared limits allow is under the upload limit`() {
        val random = Random(SEED)
        val clock = SteppingClock()
        val recorder = StateRecorder(clock)
        val keys = listOf(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES)
        // the three states the SDK has: the screen, with its two attributes, and the network and power states
        val limits = listOf("screen-automatic" to 1_000, "network" to 100, "power" to 100)
        val declarations = limits.map { (name, limit) ->
            StateDeclaration.create(
                name,
                limit,
                if (name == "screen-automatic") keys else emptyList(),
            ).also(recorder::onDeclaration)
        }
        declarations.forEach { recorder.onUpdate(update(it, text(random), clock)) }

        val journal = DirectJournal(newPartDir())
        recorder.beginJournal(journal, clock.now())
        val remaining = limits.map { it.second }.toIntArray()
        while (remaining.any { it > 0 }) {
            for (state in declarations.indices) {
                if (remaining[state] == 0) continue
                remaining[state]--
                clock.tick(CHANGE_SPACING_MS)
                val attributes = if (state == 0) keys.associateWith { text(random) } else emptyMap()
                recorder.onUpdate(update(declarations[state], text(random), clock, attributes))
            }
        }
        recorder.endJournal()
        journal.close()

        val span = readChangeLog(journal.partDir, clock)
        val measured = serializeSpan(span)
        report(
            "fullest-change-log",
            listOf("changes_listed", "json_bytes", "gzip_bytes", "journal_disk_bytes"),
            listOf(listOf(span.events.orEmpty().size, measured.json, measured.gzip, journal.bytesOnDisk())),
        )
        assertEquals(1_200, span.events.orEmpty().size)
        assertTrue(
            "the change log is ${measured.gzip} bytes gzipped, over the limit for an upload of $UPLOAD_LIMIT_BYTES",
            measured.gzip < UPLOAD_LIMIT_BYTES,
        )
    }

    private fun update(
        declaration: StateDeclaration,
        text: String,
        clock: SteppingClock,
        attributes: Map<String, String> = emptyMap(),
    ) = StateUpdate(declaration, StateValue.of(text), clock.now(), attributes)

    private fun text(random: Random): String {
        val chars = CharArray(VALUE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
        return String(chars)
    }

    /**
     * Records one session part of [states] states that all have a value before it starts, through the real recorder, journal file and
     * reader, then builds its change log. [changes] makes the part's changes.
     */
    private fun recordPart(states: Int, limit: Int, changes: (RecordedPart) -> Unit): MeasuredPart {
        val clock = SteppingClock()
        val recorder = StateRecorder(clock)
        val declared = DeclaredStates(recorder, clock, states, limit)
        declared.setInitialValues()
        val journal = DirectJournal(newPartDir())
        recorder.beginJournal(journal, clock.now())
        changes(RecordedPart(declared, clock))
        recorder.endJournal()
        journal.close()
        val span = readChangeLog(journal.partDir, clock)
        val measured = serializeSpan(span)
        return MeasuredPart(span, measured.json, measured.gzip, journal.bytesOnDisk())
    }

    private fun readChangeLog(partDir: File, clock: SteppingClock): Span {
        val read = StateJournalReader.read(partDir) as StateJournalResult.Read
        val sessionSpan = Span(
            traceId = "0af7651916cd43dd8448eb211c80319c",
            spanId = "b7ad6b7169203331",
            name = "emb-session-part",
            startTimeNanos = SteppingClock.START_MS * NANOS_PER_MS,
            endTimeNanos = clock.now() * NANOS_PER_MS,
            attributes = listOf(
                Attribute("emb.session_part_id", "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11"),
                Attribute("emb.user_session_id", "4f3c9a7d0b8e5f2a4c116c9b1f2ec1d3"),
                Attribute("emb.process_identifier", "A1B2C3D4"),
            ),
        )
        return checkNotNull(buildChangeLogSpan(read.readout, sessionSpan)) { "the journal has no change log" }
    }

    private fun serializeSpan(span: Span): Serialized {
        val json = serializer.toJson(span, Span.serializer())
        return Serialized(json.toByteArray(Charsets.UTF_8).size, gzipSize(json))
    }

    /**
     * What [stamp] adds to a log as it is serialized in Embrace's payload: its JSON, and its gzip for one log and for a batch of 100,
     * for each log of the batch.
     */
    private fun stampAdds(stamp: List<Attribute>): StampAdds {
        val plain = baseLogs()
        val stamped = plain.map { it.copy(attributes = it.attributes.orEmpty() + stamp) }
        val json = serializer.toJson(stamped[0], Log.serializer()).length - serializer.toJson(plain[0], Log.serializer()).length
        val gzipOne = gzipSize(serializer.toJson(stamped[0], Log.serializer())) - gzipSize(serializer.toJson(plain[0], Log.serializer()))
        val gzipBatch = gzipSize(batchJson(stamped)) - gzipSize(batchJson(plain))
        return StampAdds(json, gzipOne, gzipBatch.toDouble() / BATCH)
    }

    private fun batchJson(logs: List<Log>): String =
        serializer.toJson(Envelope(data = LogPayload(logs)), Envelope.logEnvelopeSerializer)

    private fun baseLogs(): List<Log> = (0 until BATCH).map { index ->
        Log(
            timeUnixNano = (SteppingClock.START_MS + index * LOG_SPACING_MS) * NANOS_PER_MS,
            severityNumber = 9,
            severityText = "INFO",
            body = "a log message that the app wrote, number $index",
            attributes = listOf(
                Attribute("log.record.uid", "%032x".format(Locale.US, index * 7919L + 104729)),
                Attribute("emb.type", "sys.log"),
            ),
        )
    }

    private fun gzipSize(text: String): Int {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return bytes.size()
    }

    private fun newPartDir(): File = File(tempFolder.root, "part-${partCount++}").apply { mkdirs() }

    private fun report(name: String, columns: List<String>, rows: List<List<Any>>) {
        val table = buildString {
            appendLine(columns.joinToString("\t"))
            rows.forEach { row -> appendLine(row.joinToString("\t") { cell -> format(cell) }) }
        }
        val dir = File("build/reports/app-state").apply { mkdirs() }
        File(dir, "$name.tsv").writeText(table)
        println("== $name ==\n$table")
    }

    private fun format(cell: Any): String = if (cell is Double) String.format(Locale.US, "%.1f", cell) else cell.toString()

    private fun DeclaredStates.alternate(state: Int, count: Int) {
        change(state, value = if (count % 2 == 0) "value-a" else "value-b")
    }

    private fun Span.attributeValue(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

    private class RecordedPart(private val states: DeclaredStates, private val clock: SteppingClock) {
        fun changeEveryState() {
            for (state in 0 until states.count) {
                clock.tick(CHANGE_SPACING_MS)
                states.change(state)
            }
        }
    }

    private class Serialized(val json: Int, val gzip: Int)

    private class MeasuredPart(val span: Span, val json: Int, val gzip: Int, val disk: Long)

    private class StampAdds(val json: Int, val gzipOne: Int, val gzipBatchPerLog: Double)

    private companion object {
        val CHANGES_BEFORE = listOf(0, 49, 499, 999, 1_999, 4_999, 9_999)
        const val CHANGE_SPACING_MS = 250L
        const val LOG_SPACING_MS = 1_000L
        const val BATCH = 100
        const val NANOS_PER_MS = 1_000_000L
        const val VALUE_LENGTH = 100
        const val SEED = 20_260_101L
        const val UPLOAD_LIMIT_BYTES = 3L * 1024 * 1024
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    }
}
