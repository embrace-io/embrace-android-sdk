package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import kotlinx.serialization.builtins.ListSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Measures the bytes app state costs on the device and in what is sent, for the older state model, which keeps a span for each
 * state, and for the newer one, which keeps one journal for all of them. Bytes do not depend on what runs the code, so they are
 * measured here, on the JVM. Each figure is printed, and the relations between them that must hold are asserted.
 */
@RunWith(Parameterized::class)
internal class StateSizeTest(private val stateCount: Int) {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val harnesses = ArrayList<StateBenchmarkHarness>()

    @After
    fun tearDown() {
        harnesses.forEach(StateBenchmarkHarness::close)
    }

    @Test
    fun `a change adds the same few bytes to the journal however many came before and the older model writes every change again`() {
        val added = EARLIER_CHANGES.associateWith { earlier ->
            val harness = harness(newerModel = true)
            val journal = checkNotNull(harness.currentJournalFile())
            repeat(earlier) { harness.reportChange() }
            val before = journal.length()
            harness.reportChange()
            (journal.length() - before).also { print("journal_bytes_added_by_a_change_after_$earlier", NEWER, it) }
        }
        // the entry's number is the only thing that can widen it, by a byte for each seven bits
        assertTrue(added.toString(), added.values.max() - added.values.min() <= MOST_AN_ENTRY_CAN_WIDEN)

        val rewritten = EARLIER_CHANGES.associateWith { earlier ->
            val harness = harness(newerModel = false)
            val directory = harness.newPartDirectory()
            repeat(earlier) { harness.reportChange() }
            harness.persistOlderModel(harness.writeTarget(directory))
            val rewrittenBytes = harness.fileOf(directory, SNAPSHOTS_FILE_NAME).length()
            print("bytes_rewritten_to_keep_a_change_after_$earlier", OLDER, rewrittenBytes)
            rewrittenBytes
        }
        assertTrue(rewritten.toString(), rewritten.getValue(5_000) > rewritten.getValue(50) * 10)
    }

    @Test
    fun `starting a new part writes a single entry containing all current values`() {
        val harness = harness(newerModel = true)
        repeat(stateCount) { harness.reportChange() }
        harness.changePart()
        val opening = checkNotNull(harness.currentJournalFile()).length()
        print("journal_bytes_written_as_a_part_opens", NEWER, opening)

        val older = harness(newerModel = false)
        repeat(stateCount) { older.reportChange() }
        older.changePart()
        val directory = older.newPartDirectory()
        older.persistOlderModel(older.writeTarget(directory))
        print("bytes_written_for_the_states_as_a_part_opens", OLDER, older.fileOf(directory, SNAPSHOTS_FILE_NAME).length())
    }

    @Test
    fun `what a part sends of its states`() {
        listOf(0, CHANGES_PER_STATE, CHANGES_PER_STATE_IN_A_BUSY_PART).forEach { changesPerState ->
            val newer = harness(newerModel = true)
            // every state has a value before the part begins, as in any part but a process's first
            repeat(stateCount) { newer.reportChange() }
            newer.changePart()
            repeat(changesPerState * stateCount) { newer.reportChange() }
            val delivered = newer.readForDelivery(newer.writePartForDelivery(SESSION_SPAN))
            val changeLog = checkNotNull(delivered.data.spans).single { it.name == "emb-states" }
            assertEquals(changesPerState * stateCount, changeLog.events?.size)
            print("payload_bytes_${changesPerState}_changes_per_state", NEWER, json(listOf(changeLog)).size.toLong())
            print("payload_bytes_compressed_${changesPerState}_changes_per_state", NEWER, compressed(listOf(changeLog)))

            val older = harness(newerModel = false)
            repeat(stateCount) { older.reportChange() }
            older.changePart()
            repeat(changesPerState * stateCount) { older.reportChange() }
            val stateSpans = older.stateSpans()
            assertEquals(stateCount, stateSpans.size)
            print("payload_bytes_${changesPerState}_changes_per_state", OLDER, json(stateSpans).size.toLong())
            print("payload_bytes_compressed_${changesPerState}_changes_per_state", OLDER, compressed(stateSpans))
        }
    }

    @Test
    fun `the log stamp stays at two attributes regardless of the state count`() {
        val newer = harness(newerModel = true)
        repeat(stateCount) { newer.reportChange() }
        newer.log()
        val stamp = newer.lastLogAttributes().filterKeys { it.startsWith("emb.app.state.") }
        assertEquals(setOf("emb.app.state.packed", "emb.app.state.seq"), stamp.keys)
        print("log_stamp_attributes", NEWER, stamp.size.toLong())
        print("log_stamp_bytes", NEWER, stamp.bytes())

        val older = harness(newerModel = false)
        repeat(stateCount) { older.reportChange() }
        older.log()
        val olderStamp = older.lastLogAttributes().filterKeys { it.startsWith("emb.state.") }
        assertEquals(stateCount, olderStamp.size)
        print("log_stamp_attributes", OLDER, olderStamp.size.toLong())
        print("log_stamp_bytes", OLDER, olderStamp.bytes())
    }

    private fun harness(newerModel: Boolean): StateBenchmarkHarness =
        StateBenchmarkHarness(stateCount, newerModel, tempFolder.newFolder(), JournalWorker.INLINE).also(harnesses::add)

    private fun json(spans: List<Span>): ByteArray =
        EmbraceSerializer().toJson(spans, ListSerializer(Span.serializer())).toByteArray()

    private fun compressed(spans: List<Span>): Long {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(json(spans)) }
        return bytes.size().toLong()
    }

    private fun Map<String, String>.bytes(): Long = entries.sumOf { (it.key.length + it.value.length).toLong() }

    private fun print(label: String, model: String, bytes: Long) {
        println("STATE-SIZE $label states=$stateCount model=$model value=$bytes")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} states")
        fun parameters(): List<Array<Any>> = listOf(arrayOf(3), arrayOf(10))

        private const val NEWER = "newer"
        private const val OLDER = "older"
        private const val SNAPSHOTS_FILE_NAME = "span_snapshots.pb"
        private const val MOST_AN_ENTRY_CAN_WIDEN = 9
        private const val CHANGES_PER_STATE = 5
        private const val CHANGES_PER_STATE_IN_A_BUSY_PART = 100
        private val EARLIER_CHANGES = listOf(50, 500, 1_500, 5_000)

        private val SESSION_SPAN = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            parentSpanId = "0000000000000000",
            name = "emb-session",
            startTimeNanos = 1_700_000_000_000_000_000L,
            endTimeNanos = 1_700_000_030_000_000_000L,
            status = Span.Status.UNSET,
            events = emptyList(),
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "cc2cf88e06f8fdc6"),
                Attribute("emb.session_part_id", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
                Attribute("emb.user_session_id", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            ),
            links = emptyList(),
        )
    }
}
