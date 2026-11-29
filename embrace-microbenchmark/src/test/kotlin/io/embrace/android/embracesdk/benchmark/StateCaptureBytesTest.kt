package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.buildCompletedSpans
import io.embrace.android.embracesdk.internal.state.GLOBAL_STATE_CHANGE_LIMIT
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.utils.SectionRecorder
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Measures what state capture costs in bytes, in the mode that makes a span for each state and in the mode that journals
 * state, by running the real span stack, the real writers of a session part and the real reader of one (see
 * [StateCaptureFixture]).
 *
 * Each test writes a table of tab-separated values under `build/reports/state-benchmarks/` and asserts only what does not vary
 * from one run to the next: the shape of what was delivered, counts, and the sizes of JSON and of files, which depend on
 * what was recorded and never on when. No compressed size is asserted: the ids on spans are random, and a compressor's output
 * moves a few bytes with them, so a gzip figure in a table can differ by a few bytes between runs.
 *
 * Every figure is of the release variant of this module's unit tests. Nothing here measures time.
 */
internal class StateCaptureBytesTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val written = BytesWrittenRecorder()

    @Before
    fun setUp() {
        SystemTrace.recorder = written
    }

    @After
    fun tearDown() {
        SystemTrace.recorder = null
    }

    /**
     * What a session part's files record as written, which is every byte the writers sent to disk for the part, appended or
     * rewritten.
     */
    private class BytesWrittenRecorder : SectionRecorder {
        private val latest = ConcurrentHashMap<String, Long>()

        fun reset() = latest.clear()

        fun bytesWritten(): Long = latest[BYTES_WRITTEN_COUNTER] ?: 0L

        override fun beginSection(sectionName: String): Boolean = false

        override fun endSection() = Unit

        override fun setCounter(name: String, value: Long) {
            latest[name] = value
        }
    }

    /**
     * Runs [block] on a fixture made from [settings], and fails if the SDK reported an error during it or applied a limit that
     * is not in [expectedLimits]: a transition rejected by a limit is not what is being measured.
     */
    private fun <T> withFixture(
        settings: StateFixtureSettings,
        expectedLimits: Set<String> = emptySet(),
        block: (StateCaptureFixture) -> T,
    ): T {
        written.reset()
        val fixture = StateCaptureFixture(settings, tempFolder.newFolder())
        try {
            return block(fixture).also {
                assertEquals("SDK errors: ${fixture.errors.describe()}", 0, fixture.errors.errors.size)
                assertEquals("limits applied", emptyMap<String, Int>(), fixture.unexpectedLimits(expectedLimits))
            }
        } finally {
            fixture.close()
        }
    }

    private fun settings(mode: StateMode, states: Int, limit: Int = V1_LIFTED_LIMIT, rendering: String = "") =
        StateFixtureSettings(mode = mode, stateCount = states, changeLimit = limit, rendering = rendering)

    /**
     * The limit on changes of a state: lifted for the mode that makes a span for each state, and the one the SDK has by
     * default for the mode that journals, unless [journalLimit] is given.
     */
    private fun settingsFor(mode: StateMode, states: Int, journalLimit: Int = StateFixtureSettings.DEFAULT_CHANGE_LIMIT) =
        settings(mode, states, if (mode == StateMode.SPANS) V1_LIFTED_LIMIT else journalLimit)

    private fun writeTable(name: String, header: List<String>, rows: List<List<Any?>>) {
        val dir = File("build/reports/state-benchmarks").apply { mkdirs() }
        val text = (listOf(header) + rows).joinToString(separator = "\n", postfix = "\n") { it.joinToString("\t") }
        File(dir, "$name.tsv").writeText(text)
    }

    private class PartMeasure(val bytes: PayloadBytes, val diskBytes: Long, val spanCount: Int)

    /**
     * The second session part of a process, in which every state is already declared and no change was made before the part:
     * the first part also carries a count of the changes made before it opened, which no later part does.
     */
    private fun measurePart(settings: StateFixtureSettings, changesPerState: Int): PartMeasure = withFixture(settings) { fixture ->
        fixture.startInLaterPart()
        fixture.changeAll(changesPerState)
        fixture.endPart()
        fixture.drain()
        val part = fixture.read()
        if (settings.mode == StateMode.JOURNALED) {
            val log = part.envelope.data.spans.orEmpty().single { it.name == StateAttributes.CHANGE_LOG_SPAN_NAME }
            assertEquals(settings.stateCount * changesPerState, log.events?.size ?: 0)
        } else {
            assertEquals(settings.stateCount, part.envelope.data.spans.orEmpty().count { it.name.orEmpty().startsWith("emb-state-") })
        }
        PartMeasure(bytesOf(part.envelope), folderBytes(fixture.partFolder()), part.envelope.data.spans.orEmpty().size)
    }

    /**
     * What a part with [states] states changed [changes] times each weighs more than [floor], which is the same part in the
     * mode that makes a span for each state with no state at all. Both modes are taken over that one floor, so what the
     * journaled mode costs with no state (a journal and an empty change log in every part) shows in its figures.
     */
    private fun measureDifference(mode: StateMode, states: Int, changes: Int, floor: PartMeasure): Triple<Long, Long, Long> {
        val measured = measurePart(settingsFor(mode, states), changes)
        val bytes = measured.bytes - floor.bytes
        return Triple(bytes.json, bytes.gzip, measured.diskBytes - floor.diskBytes)
    }

    @Test
    fun `what state adds to a session part`() {
        val floors = StateMode.entries.map { mode -> mode to measurePart(settingsFor(mode, 0), 0) }
        writeTable(
            "part-floor",
            listOf("mode", "payload_json", "payload_gzip", "disk_bytes", "spans_in_payload"),
            floors.map { (mode, part) -> listOf(mode, part.bytes.json, part.bytes.gzip, part.diskBytes, part.spanCount) },
        )

        val v1Floor = measurePart(settingsFor(StateMode.SPANS, 0), 0)
        val shapes = listOf(1 to 0, 3 to 0, 10 to 0, 20 to 0) +
            listOf(3, 10).flatMap { states -> listOf(0, 5, 20, 50, 100).map { states to it } }
        val rows = shapes.map { (states, changes) ->
            val v1 = measureDifference(StateMode.SPANS, states, changes, v1Floor)
            val journaled = measureDifference(StateMode.JOURNALED, states, changes, v1Floor)
            listOf(
                states, changes,
                v1.first, v1.second, v1.third,
                journaled.first, journaled.second, journaled.third,
            )
        }
        // the figures of both modes are over the floor of the mode that makes a span for each state (see part-floor), and the
        // disk figure of that mode is its best case: the part is written out once after it ends, so every delayed write of a
        // span has coalesced into one, where over a part's life each is written again (see the persist-one-change table)
        writeTable(
            "part-added-by-state",
            listOf(
                "states", "changes_per_state",
                "v1_json_over_v1_floor", "v1_gzip_over_v1_floor", "v1_disk_single_write_over_v1_floor",
                "journaled_json_over_v1_floor", "journaled_gzip_over_v1_floor", "journaled_disk_over_v1_floor",
            ),
            rows,
        )

        // what a state adds is more with more states and with more changes of them, in both modes
        val byShape = shapes.zip(rows).toMap()
        listOf(2, 5).forEach { column ->
            listOf(1 to 0, 3 to 0, 10 to 0, 20 to 0).zipWithNext().forEach { (fewer, more) ->
                assertTrue(
                    "column $column grew from ${byShape.getValue(fewer)} to ${byShape.getValue(more)}",
                    (byShape.getValue(more)[column] as Long) > (byShape.getValue(fewer)[column] as Long),
                )
            }
        }
        listOf(2, 5).forEach { column ->
            listOf(3, 10).forEach { states ->
                val series = listOf(0, 5, 20, 50, 100).map { (rows[shapes.lastIndexOf(states to it)][column] as Long) }
                assertEquals(series.sorted(), series)
            }
        }
    }

    private class Ceiling(
        val delivered: Int,
        val dropped: Int,
        val bytes: PayloadBytes,
        val changeLogBytes: PayloadBytes,
        val journalFileBytes: Long,
        val recordBytes: Double,
    )

    private fun ceilingOf(limit: Int, rounds: Int): Ceiling = withFixture(
        settingsFor(StateMode.JOURNALED, 10, limit),
        expectedLimits = setOf(StateRecorder.GLOBAL_LIMIT_REACHED),
    ) { fixture ->
        fixture.startInLaterPart()
        fixture.drain()
        val journal = File(fixture.partFolder(), STATE_JOURNAL_FILE_NAME)
        val before = journal.length()

        // a record's size is taken over the changes the journal lists, which is every change in the first 1,000 rounds
        val measuredRounds = minOf(rounds, 1_000)
        fixture.changeAll(measuredRounds)
        fixture.drain()
        val recordBytes = (journal.length() - before).toDouble() / (10 * measuredRounds)
        fixture.changeAll(rounds - measuredRounds)
        fixture.drain()
        fixture.endPart()
        fixture.drain()
        val part = fixture.read()
        val contents = checkNotNull(part.journal)
        val log = part.envelope.data.spans.orEmpty().single { it.name == StateAttributes.CHANGE_LOG_SPAN_NAME }
        val dropped = log.attributes.orEmpty().firstOrNull { it.key == StateAttributes.DROPPED_CHANGES }?.data?.toInt() ?: 0
        assertEquals(contents.changes.size, log.events?.size)
        if (dropped > 0) {
            for (index in 0 until 10) {
                val name = StateCaptureFixture.stateName(index)
                val final = log.attributes.orEmpty().single { it.key == StateAttributes.FINAL_VALUE_PREFIX + name }
                assertEquals(fixture.currentValue(index), final.data)
            }
        }
        Ceiling(
            delivered = contents.changes.size,
            dropped = dropped,
            bytes = bytesOf(part.envelope),
            changeLogBytes = bytesOfJson(log, Span.serializer()),
            journalFileBytes = journal.length(),
            recordBytes = recordBytes,
        )
    }

    @Test
    fun `a journal filled to the shared limit`() {
        val full = ceilingOf(limit = 1_000, rounds = 1_000)
        val over = ceilingOf(limit = 1_100, rounds = 1_100)

        assertEquals(GLOBAL_STATE_CHANGE_LIMIT, full.delivered)
        assertEquals(0, full.dropped)
        assertEquals(GLOBAL_STATE_CHANGE_LIMIT, over.delivered)
        assertEquals(1_000, over.dropped)

        writeTable(
            "journal-ceiling",
            listOf(
                "case", "changes_made", "changes_delivered", "changes_dropped", "payload_json", "payload_gzip",
                "change_log_span_json", "change_log_span_gzip", "journal_file_bytes", "bytes_per_journal_record",
            ),
            listOf("at the limit" to (full to 10_000), "1,000 more than it holds" to (over to 11_000)).map { (label, pair) ->
                val (ceiling, made) = pair
                listOf(
                    label, made, ceiling.delivered, ceiling.dropped, ceiling.bytes.json, ceiling.bytes.gzip,
                    ceiling.changeLogBytes.json, ceiling.changeLogBytes.gzip, ceiling.journalFileBytes, "%.2f".format(ceiling.recordBytes),
                )
            },
        )
        // a record's size does not depend on how many precede it
        assertEquals(full.recordBytes, over.recordBytes, 0.0)
    }

    private class Persisted(val bytes: Long, val spanEvents: Int?)

    private fun persistOneMore(mode: StateMode, alreadyMade: Int): Persisted =
        withFixture(settings(mode, 1, limit = if (mode == StateMode.SPANS) V1_LIFTED_LIMIT else 10_000), expectedLimits = if (mode == StateMode.SPANS) SPAN_FULL else emptySet()) { fixture ->
            fixture.startInLaterPart()
            fixture.change(0, alreadyMade)
            fixture.drain()
            val before = written.bytesWritten()
            fixture.change(0)
            fixture.drain()
            val bytes = written.bytesWritten() - before
            fixture.endPart()
            fixture.drain()
            val spanEvents = if (mode == StateMode.SPANS) {
                fixture.read().envelope.data.spans.orEmpty().single { it.name.orEmpty().startsWith("emb-state-") }.events?.size
            } else {
                null
            }
            Persisted(bytes, spanEvents)
        }

    @Test
    fun `bytes written to persist a single further transition`() {
        val alreadyMade = listOf(0, 49, 499, 999, 1_999, 4_999, 9_999)
        val rows = alreadyMade.map { it to (persistOneMore(StateMode.SPANS, it) to persistOneMore(StateMode.JOURNALED, it)) }
        writeTable(
            "persist-one-change",
            listOf("changes_already_made", "v1_bytes_written", "v1_span_events_at_end", "journaled_bytes_written"),
            rows.map { (made, pair) -> listOf(made, pair.first.bytes, pair.first.spanEvents, pair.second.bytes) },
        )
        val journaled = rows.map { it.second.second.bytes }.distinct()
        assertEquals("the journaled figure varies: $journaled", 1, journaled.size)
        assertTrue(journaled.single() > 0)
        // the span stops taking events at the SDK's limit, whatever the data source passes on
        rows.forEach { (made, pair) -> assertEquals(minOf(made + 1, SPAN_EVENT_LIMIT), pair.first.spanEvents) }
    }

    @Test
    fun `reporting and switching parts return while the persistence worker is paused`() {
        StateMode.entries.forEach { mode ->
            withFixture(settings(mode, 3, limit = 100)) { fixture ->
                // run on a thread of its own, so that a wait on the worker is a failed test and not a hung one
                var failure: Throwable? = null
                val reporter = thread(name = "state-benchmark-reporter") {
                    try {
                        fixture.start()
                        fixture.change(0)
                        fixture.log("after the change")
                        fixture.changePart()
                        fixture.change(1)
                        fixture.log("after the part change")
                    } catch (exc: Throwable) {
                        failure = exc
                    }
                }
                reporter.join(TimeUnit.SECONDS.toMillis(HANG_GUARD_SECONDS))
                assertTrue("$mode: the reporting thread did not return with the worker held", !reporter.isAlive)
                failure?.let { throw AssertionError("$mode: $it", it) }
                assertTrue("$mode: the worker was handed nothing", fixture.workers.persistence.queuedCount() > 0)

                val logs = fixture.logSink.logsForNextBatch()
                val last = logs.last().attributes.orEmpty().associate { it.key to it.data }
                val earlier = logs.first().attributes.orEmpty().associate { it.key to it.data }
                if (mode == StateMode.JOURNALED) {
                    assertTrue(last.getValue(StateAttributes.PACKED).orEmpty().contains("state-1=${StateCaptureFixture.valueOf(1)}"))
                    assertTrue(earlier.getValue(StateAttributes.PACKED).orEmpty().contains("state-0=${StateCaptureFixture.valueOf(1)}"))
                } else {
                    assertEquals(StateCaptureFixture.valueOf(1), last["emb.state.state-1"])
                    assertEquals(StateCaptureFixture.valueOf(1), earlier["emb.state.state-0"])
                }
                fixture.drain()
            }
        }
    }

    @Test
    fun `bytes the per-event sequence number adds to the delivered span`() {
        val rows = listOf(100, 1_000, 10_000).map { changes ->
            withFixture(settingsFor(StateMode.JOURNALED, 10, journalLimit = 1_000)) { fixture ->
                fixture.startInLaterPart()
                fixture.changeAll(changes / 10)
                fixture.endPart()
                fixture.drain()
                val log = fixture.read().envelope.data.spans.orEmpty().single { it.name == StateAttributes.CHANGE_LOG_SPAN_NAME }
                assertEquals(changes, log.events?.size)
                val without = log.copy(
                    events = log.events.orEmpty().map { event ->
                        event.copy(attributes = event.attributes.orEmpty().filterNot { it.key == StateAttributes.SEQ })
                    },
                )
                val withSeq = bytesOfJson(log, Span.serializer())
                val withoutSeq = bytesOfJson(without, Span.serializer())
                val added = withSeq - withoutSeq
                listOf(
                    changes, withSeq.json, withoutSeq.json, "%.2f".format(added.json.toDouble() / changes),
                    withSeq.gzip, withoutSeq.gzip, "%.2f".format(added.gzip.toDouble() / changes),
                )
            }
        }
        writeTable(
            "sequence-number-on-changes",
            listOf(
                "changes", "json_with_seq", "json_without_seq", "json_bytes_added_per_event",
                "gzip_with_seq", "gzip_without_seq", "gzip_bytes_added_per_event",
            ),
            rows,
        )
        rows.forEach { assertTrue((it[1] as Long) > (it[2] as Long)) }
    }

    private fun attributesOf(log: Log): Map<String, String?> = log.attributes.orEmpty().associate { it.key.orEmpty() to it.data }

    private fun payloadLogs(settings: StateFixtureSettings, count: Int): List<Log> = withFixture(settings) { fixture ->
        fixture.start()
        repeat(count) { fixture.log("${StateCaptureFixture.LOG_MESSAGE} $it") }
        fixture.logSink.logsForNextBatch().also { assertEquals(count, it.size) }
    }

    private fun appLogs(settings: StateFixtureSettings, count: Int): List<Log> = withFixture(settings) { fixture ->
        fixture.start()
        repeat(count) { fixture.log("${StateCaptureFixture.LOG_MESSAGE} $it") }
        fixture.awaitAppLogs(count)
        fixture.appLogs!!.records.map { it.toEmbracePayload() }.also { assertEquals(count, it.size) }
    }

    private class LogBytes(val json: Long, val gzip: Long, val gzipPerLogInBatch: Double)

    private fun measureLogs(logs: List<Log>): LogBytes {
        val one = bytesOfJson(logs.first(), Log.serializer())
        val batch = bytesOfJson(LogPayload(logs), LogPayload.serializer())
        return LogBytes(one.json, one.gzip, batch.gzip.toDouble() / logs.size)
    }

    @Test
    fun `bytes added to a log by each form of the stamp`() {
        val batch = 100
        val packedFloor = measureLogs(payloadLogs(settings(StateMode.JOURNALED, 0), batch))
        val plainFloor = measureLogs(appLogs(StateFixtureSettings(StateMode.JOURNALED, 0, appLogExporter = true, retainAppTelemetry = true), batch))
        val v1Floor = measureLogs(payloadLogs(settings(StateMode.SPANS, 0), batch))
        val rows = listOf(1, 3, 10, 20).map { states ->
            val packedLogs = payloadLogs(settings(StateMode.JOURNALED, states), batch)
            val packed = measureLogs(packedLogs)
            val plain = measureLogs(
                appLogs(StateFixtureSettings(StateMode.JOURNALED, states, appLogExporter = true, retainAppTelemetry = true), batch),
            )
            val v1Logs = payloadLogs(settings(StateMode.SPANS, states), batch)
            val v1 = measureLogs(v1Logs)

            assertTrue(attributesOf(packedLogs.first()).containsKey(StateAttributes.PACKED))
            assertTrue(attributesOf(v1Logs.first()).containsKey("emb.state.state-0"))
            listOf(
                states,
                packed.json - packedFloor.json, packed.gzip - packedFloor.gzip, fmt(packed.gzipPerLogInBatch - packedFloor.gzipPerLogInBatch),
                plain.json - plainFloor.json, plain.gzip - plainFloor.gzip, fmt(plain.gzipPerLogInBatch - plainFloor.gzipPerLogInBatch),
                v1.json - v1Floor.json, v1.gzip - v1Floor.gzip, fmt(v1.gzipPerLogInBatch - v1Floor.gzipPerLogInBatch),
            )
        }
        writeTable(
            "log-stamp",
            listOf(
                "states",
                "embrace_copy_json", "embrace_copy_gzip_single", "embrace_copy_gzip_each_of_100",
                "app_record_json", "app_record_gzip_single", "app_record_gzip_each_of_100",
                "v1_json", "v1_gzip_single", "v1_gzip_each_of_100",
            ),
            rows,
        )
        rows.zipWithNext().forEach { (fewer, more) ->
            listOf(1, 4, 7).forEach { column -> assertTrue((more[column] as Long) > (fewer[column] as Long)) }
        }
    }

    private fun fmt(value: Double): String = "%.2f".format(value)

    private fun Span.withoutAttributes(vararg keys: String): Span =
        copy(attributes = attributes.orEmpty().filterNot { it.key in keys })

    private fun protobufBytes(span: Span): Int = SpanCollection.ADAPTER.encode(buildCompletedSpans(listOf(span))).size

    @Test
    fun `bytes the sequence numbers add to a span`() {
        val rows = listOf(0, 330, 3_300).map { before ->
            withFixture(settings(StateMode.JOURNALED, 3, limit = 10_000)) { fixture ->
                fixture.startInLaterPart()
                fixture.changeAll(before / 3)
                val span = fixture.startSpan()
                fixture.changeAll(1)
                span.stop()
                fixture.endPart()
                fixture.drain()
                val delivered = fixture.read().envelope.data.spans.orEmpty().single { it.name == StateCaptureFixture.SPAN_NAME }
                val numbers = delivered.attributes.orEmpty().filter { it.key == StateAttributes.SEQ || it.key == StateAttributes.END_SEQ }
                assertEquals(2, numbers.size)
                val bare = delivered.withoutAttributes(StateAttributes.SEQ, StateAttributes.END_SEQ)
                val json = bytesOfJson(delivered, Span.serializer()).json - bytesOfJson(bare, Span.serializer()).json
                val protobuf = protobufBytes(delivered) - protobufBytes(bare)
                listOf(
                    before, numbers.first { it.key == StateAttributes.SEQ }.data, numbers.first { it.key == StateAttributes.END_SEQ }.data,
                    json, protobuf,
                )
            }
        }
        writeTable(
            "span-numbers",
            listOf("changes_before_span", "seq", "end_seq", "json_bytes_added", "protobuf_bytes_added"),
            rows,
        )
        rows.forEach { assertTrue((it[3] as Long) > 0 && (it[4] as Int) > 0) }

        val verboseRows = listOf(3, 10).flatMap { states ->
            listOf(false, true).map { changed ->
                withFixture(
                    StateFixtureSettings(
                        StateMode.JOURNALED, states, rendering = "verbose", appSpanExporter = true, retainAppTelemetry = true,
                    ),
                ) { fixture ->
                    fixture.start()
                    val span = fixture.startSpan()
                    if (changed) {
                        fixture.changeAll(1)
                    }
                    span.stop()
                    fixture.awaitAppSpans(1)
                    val exported = fixture.appSpans!!.spans.single { it.name == StateCaptureFixture.SPAN_NAME }
                    val added = exported.attributes.filter { (key, _) -> VERBOSE_PREFIXES.any(key::startsWith) }
                    val bytes = added.entries.sumOf { (key, value) -> key.toByteArray().size + value.toString().toByteArray().size }
                    assertTrue(exported.attributes.containsKey(StateAttributes.SEQ))
                    assertEquals(if (changed) 2 * states else states, added.size)
                    listOf(states, if (changed) "every state changed during the span" else "no state changed during the span", added.size, bytes)
                }
            }
        }
        writeTable(
            "span-verbose-rendering",
            listOf("states", "case", "attributes_added", "utf8_bytes_of_keys_and_values"),
            verboseRows,
        )
    }

    private fun shapeOf(record: io.opentelemetry.kotlin.logging.data.LogRecordData): Pair<Int, Int> {
        val attributes = record.attributes
        return attributes.size to attributes.entries.sumOf { (key, value) -> key.toByteArray().size + value.toString().toByteArray().size }
    }

    /**
     * Size of what an app's log exporter receives for a part's first record, for a change with a value before it and for a state's
     * first value. Each row holds as many states as its label says: the rows of a change with a value before it and of the
     * snapshot come from a fixture whose states all started before the part, and the row of a state's first value from one
     * whose last state starts once the part is open, so that its first value is a change with no value before it.
     */
    @Test
    fun `size of the events an app log exporter receives`() {
        val rows = listOf(3, 10).flatMap { states ->
            listOf("association", "verbose").flatMap { rendering ->
                val settings = StateFixtureSettings(
                    StateMode.JOURNALED, states, rendering = rendering, appLogExporter = true, retainAppTelemetry = true,
                )
                val withPrevious = withFixture(settings) { fixture ->
                    fixture.start()
                    fixture.change(0)
                    fixture.drain()
                    fixture.awaitAppLogs(2)
                    val (snapshot, change) = fixture.appLogs!!.records.take(2)
                    assertTrue(!snapshot.attributes.containsKey(StateAttributes.NAME))
                    assertTrue(change.attributes.containsKey(StateAttributes.PREVIOUS_VALUE))
                    snapshot to change
                }
                val first = withFixture(settings) { fixture ->
                    fixture.start(deferred = 1)
                    fixture.startState(states - 1)
                    fixture.drain()
                    fixture.awaitAppLogs(2)
                    fixture.appLogs!!.records[1].also { assertTrue(!it.attributes.containsKey(StateAttributes.PREVIOUS_VALUE)) }
                }
                listOf(
                    "a state's first change" to first,
                    "a change with a previous value" to withPrevious.second,
                    "the snapshot a part opens with" to withPrevious.first,
                ).map { (label, record) ->
                    val (count, bytes) = shapeOf(record)
                    listOf(states, rendering, label, count, bytes)
                }
            }
        }
        writeTable(
            "change-events",
            listOf("states", "rendering", "event", "attributes", "utf8_bytes_of_keys_and_values"),
            rows,
        )
        // an event in the verbose rendering carries every state's value besides what the association rendering carries
        rows.chunked(3).chunked(2).forEach { (association, verbose) ->
            association.zip(verbose).forEach { (plain, full) -> assertTrue((full[3] as Int) >= (plain[3] as Int)) }
        }
        assertNotNull(rows)
    }

    private companion object {
        const val BYTES_WRITTEN_COUNTER = "mf-bytes-written"
        const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"

        /**
         * A limit that no run passes, for the mode that makes a span for each state: it lifts the SDK's cap of 100 transitions
         * per state within a part.
         */
        const val V1_LIFTED_LIMIT = 1_000_000

        /**
         * How many events a span of the SDK's takes.
         */
        const val SPAN_EVENT_LIMIT = 2_000

        /**
         * What is applied where a span has taken all the events it takes.
         */
        val SPAN_FULL: Set<String> = setOf("span_event")
        const val HANG_GUARD_SECONDS = 60L

        val VERBOSE_PREFIXES = listOf(
            StateAttributes.VALUE_PREFIX,
            StateAttributes.VALUE_TYPE_PREFIX,
            StateAttributes.END_VALUE_PREFIX,
            StateAttributes.END_VALUE_TYPE_PREFIX,
        )
    }
}
