package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

internal class StateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val directory = SessionPartDirectory(1_700_000_000_000, "uuid", "user", "part")
    private lateinit var sessionsDir: File
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private val appended = mutableListOf<String>()
    private val dropped = mutableListOf<String>()

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("parts")
        File(sessionsDir, directory.dirName).mkdirs()
        executor = BlockingScheduledExecutorService(blockingMode = false)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    @Test
    fun `every kind of record survives the round trip through its bytes`() {
        val records = listOf(
            open(),
            change(seq = 41, value = "café 😀", attributes = listOf(JournalAttribute("k", "v"))),
            JournalRecord.LimitReached("network", 100, 42, -5),
            JournalRecord.LimitReached(null, 10_000, 43, 1_700_000_000_002),
            JournalRecord.Close(
                lastSeq = 44,
                refusedTotal = 2,
                globalLimit = 10_000,
                states = listOf(
                    ClosedState("network", 1, 3, 100, JournalValue("network", "none", false), 44),
                    ClosedState("screen", 0, 2, null, null, null),
                ),
            ),
            JournalRecord.Stop,
        )
        val read = records.map { record ->
            val bytes = JournalCodec.encode(record)
            JournalCodec.decode(bytes, JournalCodec.LENGTH_BYTES, bytes.size - JournalCodec.LENGTH_BYTES)
        }
        assertEquals(records.map(::describe), read.map(::describe))
    }

    @Test
    fun `a change appends one record and leaves earlier bytes untouched`() {
        val writer = writer()
        writer.append(open())
        var before = journalBytes()
        repeat(1000) { i ->
            writer.append(change(seq = 41L + i, value = "wifi"))
            val after = journalBytes()
            assertArrayEquals(before, after.copyOf(before.size))
            before = after
        }
        // identical content grows only with the varint encoding of the sequence number; the length prefix is four bytes
        val first = JournalCodec.encode(change(seq = 1, value = "wifi"))
        val thousandth = JournalCodec.encode(change(seq = 1000, value = "wifi"))
        assertEquals(varintWidth(1000) - varintWidth(1), thousandth.size - first.size)
        assertEquals(4, JournalCodec.LENGTH_BYTES)
    }

    @Test
    fun `records are appended in the order handed over and read back`() {
        val writer = writer()
        writer.append(open(), callback("open"))
        writer.append(change(seq = 41, value = "none"), callback("41"))
        writer.append(change(seq = 42, value = "wifi"), callback("42"))
        writer.append(JournalRecord.Close(42, 0, null, emptyList()), callback("close"))

        assertEquals(listOf("open", "41", "42", "close"), appended)
        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L, 42L), journal.changes.map { it.seq })
        assertTrue(journal.isWhole)
        assertEquals(42L, journal.highestSeq)
    }

    @Test
    fun `the writer halts on the first record over the size limit and rejects every record after it`() {
        val small = JournalCodec.encode(change(seq = 41, value = "a")).size
        val limit = JournalCodec.HEADER.size + JournalCodec.encode(open()).size + small + JournalCodec.STOP_RECORD_SIZE
        val writer = writer(maxFileBytes = limit.toLong())
        writer.append(open())
        writer.append(change(seq = 41, value = "a"), callback("41"))
        writer.append(change(seq = 42, value = "a much longer value that does not fit"), callback("42"))
        writer.append(change(seq = 43, value = "a"), callback("43"))

        assertEquals(listOf("41"), appended)
        assertEquals(listOf("42", "43"), dropped)
        assertTrue(writer.isStopped)
        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertTrue(journal.stopped)
        assertFalse(journal.undecodable)
    }

    @Test
    fun `a record larger than the per-record limit halts the journal`() {
        val writer = writer(maxRecordBytes = 64)
        writer.append(open())
        writer.append(change(seq = 41, value = "x".repeat(100)), callback("41"))
        assertEquals(listOf("41"), dropped)
        assertTrue((StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal.stopped)
    }

    @Test
    fun `an opening that cannot be written leaves no journal`() {
        val writer = writer(maxRecordBytes = 8)
        writer.append(open(), callback("open"))
        assertEquals(listOf("open"), dropped)
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(journalFile().takeIf { it.exists() }?.readBytes()))
    }

    @Test
    fun `a partially failed write is truncated to the last complete record and then a stop record is appended`() {
        var failures = 0
        val writer = writer { out, bytes ->
            if (failures > 0) {
                failures--
                out.write(bytes, 0, bytes.size / 2)
                throw IOException("disk full")
            }
            out.write(bytes)
        }
        writer.append(open())
        writer.append(change(seq = 41, value = "none"))
        failures = 1
        writer.append(change(seq = 42, value = "wifi"), callback("42"))

        assertEquals(listOf("42"), dropped)
        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertTrue(journal.stopped)
        assertFalse(journal.undecodable)
    }

    @Test
    fun `a record that fails to encode stops the journal the way a failed write does, with a stop record after it`() {
        var encodeFailures = 0
        val writer = writer(encode = { record ->
            if (encodeFailures > 0) {
                encodeFailures--
                error("cannot encode")
            }
            JournalCodec.encode(record)
        })
        writer.append(open())
        writer.append(change(seq = 41, value = "none"))
        encodeFailures = 1
        writer.append(change(seq = 42, value = "wifi"), callback("42"))
        assertFalse(writer.append(change(seq = 43, value = "none")))

        assertEquals(listOf("42"), dropped)
        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertTrue(journal.stopped)
        assertFalse(journal.undecodable)
    }

    @Test
    fun `an error thrown while encoding a record is handled like any other encoding failure`() {
        var fail = false
        val writer = writer(encode = { record ->
            if (fail) {
                throw StackOverflowError("simulated")
            }
            JournalCodec.encode(record)
        })
        writer.append(open())
        writer.append(change(seq = 41, value = "none"))
        fail = true
        writer.append(change(seq = 42, value = "wifi"))

        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertTrue(journal.stopped)
    }

    @Test
    fun `a failed first write truncates the file to zero bytes, adds no stop marker and reads back as absent`() {
        var stops = 0
        val writer = writer { out, bytes ->
            out.write(bytes, 0, bytes.size / 2)
            throw IOException("disk full")
        }
        writer.stopListener = { stops++ }
        writer.append(open(), callback("open"))

        assertTrue(writer.isStopped)
        assertEquals(listOf("open"), dropped)
        assertEquals(1, stops)
        assertEquals(0L, journalFile().length())
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(journalBytes()))
    }

    @Test
    fun `if the stop record cannot be written either, the journal reads as interrupted rather than stopped`() {
        var failures = 0
        val writer = writer { out, bytes ->
            if (failures > 0) {
                failures--
                out.write(bytes, 0, bytes.size / 2)
                throw IOException("disk full")
            }
            out.write(bytes)
        }
        writer.append(open())
        writer.append(change(seq = 41, value = "none"))
        failures = 2
        writer.append(change(seq = 42, value = "wifi"))

        assertTrue(writer.isStopped)
        val journal = (StateJournalReader.read(journalBytes()) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertFalse(journal.stopped)
        assertFalse(journal.isWhole)
    }

    @Test
    fun `a record that cannot be handed to a worker that was shut down stops the journal`() {
        val pool = Executors.newSingleThreadScheduledExecutor().also { it.shutdown() }
        val writer = StateJournalWriter(target(), BackgroundWorker(pool), errorHandler)
        assertFalse(writer.append(open(), callback("open")))
        assertTrue(writer.isStopped)
        assertEquals(listOf("open"), dropped)
        assertFalse(writer.append(change(seq = 41, value = "a")))
    }

    @Test
    fun `a record that cannot be handed to a worker that throws stops the journal`() {
        val throwing = Proxy.newProxyInstance(
            ScheduledExecutorService::class.java.classLoader,
            arrayOf(ScheduledExecutorService::class.java),
        ) { _, _, _ -> throw IllegalStateException("boom") } as ScheduledExecutorService
        val writer = StateJournalWriter(target(), BackgroundWorker(throwing), errorHandler)
        assertFalse(writer.append(open()))
        assertTrue(writer.isStopped)
    }

    @Test
    fun `a missing, empty or version-only file, or a truncated first record, yields no journal`() {
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(null))
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(ByteArray(0)))
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(JournalCodec.HEADER))
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(JournalCodec.HEADER.copyOf(3)))
        val opening = JournalCodec.encode(open())
        assertEquals(JournalReadResult.Absent, StateJournalReader.read(JournalCodec.HEADER + opening.copyOf(opening.size - 1)))
    }

    @Test
    fun `a journal of another version, with no version, or not opening with an opening is left unread`() {
        val opening = JournalCodec.encode(open())
        val otherVersion = JournalCodec.HEADER.copyOf().also { it[it.size - 1] = 9 }
        assertTrue(StateJournalReader.read(otherVersion + opening) is JournalReadResult.Unread)
        assertTrue(StateJournalReader.read(opening) is JournalReadResult.Unread)
        assertTrue(StateJournalReader.read(JournalCodec.HEADER + JournalCodec.encode(change(41, "a"))) is JournalReadResult.Unread)
        val garbled = JournalCodec.HEADER + byteArrayOf(0, 0, 0, 2, 99, 99)
        assertTrue(StateJournalReader.read(garbled) is JournalReadResult.Unread)
    }

    @Test
    fun `a final record truncated by a kill is dropped while earlier records are kept`() {
        val bytes = JournalCodec.HEADER + JournalCodec.encode(open()) + JournalCodec.encode(change(41, "none")) +
            JournalCodec.encode(change(42, "wifi"))
        val journal = (StateJournalReader.read(bytes.copyOf(bytes.size - 2)) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), journal.changes.map { it.seq })
        assertFalse(journal.stopped)
        assertFalse(journal.isWhole)
        assertNull(journal.close)
    }

    @Test
    fun `reading stops at a complete record that fails to decode, and at an out-of-order change`() {
        val undecodable = JournalCodec.HEADER + JournalCodec.encode(open()) + JournalCodec.encode(change(41, "a")) +
            byteArrayOf(0, 0, 0, 1, 77) + JournalCodec.encode(change(42, "b"))
        val first = (StateJournalReader.read(undecodable) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), first.changes.map { it.seq })
        assertTrue(first.undecodable)
        assertTrue(first.stopped)

        val outOfOrder = JournalCodec.HEADER + JournalCodec.encode(open()) + JournalCodec.encode(change(41, "a")) +
            JournalCodec.encode(change(41, "b")) + JournalCodec.encode(change(43, "c"))
        val second = (StateJournalReader.read(outOfOrder) as JournalReadResult.Read).journal
        assertEquals(listOf(41L), second.changes.map { it.seq })
        assertTrue(second.stopped)
        assertFalse(second.undecodable)

        val tooLong = JournalCodec.HEADER + JournalCodec.encode(open()) + byteArrayOf(0x7F, 0, 0, 0)
        assertTrue((StateJournalReader.read(tooLong) as JournalReadResult.Read).journal.undecodable)
    }

    @Test
    fun `a complete record with an overflowing varint in a length, count or sequence number is marked undecodable`() {
        val overflow = byteArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, 1)
        val earlier = JournalCodec.HEADER + JournalCodec.encode(open()) + JournalCodec.encode(change(41, "a"))
        // a change whose name's length overflows, then one whose attribute count overflows
        val badName = byteArrayOf(2, 42, 2) + overflow
        val badCount = byteArrayOf(2, 42, 2, 1, 110, 1, 98, 0) + overflow
        // a change whose sequence number reads past the range of a long
        val badSeq = byteArrayOf(2) + overflow + byteArrayOf(2, 1, 110, 1, 98, 0, 0)
        // an opening whose count of values overflows, as the first record
        val badOpening = byteArrayOf(1, 2, 0) + overflow
        listOf(badName, badCount, badSeq).forEach { body ->
            val bytes = earlier + framed(body) + JournalCodec.encode(change(43, "c"))
            val journal = (StateJournalReader.read(bytes) as JournalReadResult.Read).journal
            assertEquals(listOf(41L), journal.changes.map { it.seq })
            assertTrue(journal.undecodable)
            assertTrue(journal.stopped)
        }
        assertTrue(StateJournalReader.read(JournalCodec.HEADER + framed(badOpening)) is JournalReadResult.Unread)
        val unknownKind = earlier + framed(byteArrayOf(99, 1, 2, 3))
        assertTrue((StateJournalReader.read(unknownKind) as JournalReadResult.Read).journal.undecodable)
    }

    @Test
    fun `the journal's highest sequence number includes the first change refused by each limit`() {
        val bytes = JournalCodec.HEADER + JournalCodec.encode(open()) + JournalCodec.encode(change(41, "a")) +
            JournalCodec.encode(JournalRecord.LimitReached("network", 1, 43, 1))
        assertEquals(43L, (StateJournalReader.read(bytes) as JournalReadResult.Read).journal.highestSeq)
    }

    private fun writer(
        maxFileBytes: Long = 12L * 1024 * 1024,
        maxRecordBytes: Long = 1024L * 1024,
        encode: (JournalRecord) -> ByteArray = JournalCodec::encode,
        writeBytes: (FileOutputStream, ByteArray) -> Unit = { out, bytes -> out.write(bytes) },
    ) = StateJournalWriter(target(), BackgroundWorker(executor), errorHandler, maxFileBytes, maxRecordBytes, writeBytes, encode)

    private fun target() = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { directory }

    private fun journalFile() = File(File(sessionsDir, directory.dirName), "state_journal.bin")

    private fun journalBytes() = journalFile().readBytes()

    private fun varintWidth(value: Long): Int = (64 - java.lang.Long.numberOfLeadingZeros(value) + 6) / 7

    private fun framed(body: ByteArray): ByteArray =
        byteArrayOf(0, 0, (body.size shr 8).toByte(), body.size.toByte()) + body

    private fun callback(name: String) = object : AppendCallback {
        override fun onAppended() {
            appended.add(name)
        }

        override fun onDropped() {
            dropped.add(name)
        }
    }

    private fun open() = JournalRecord.Open(
        startTimeMs = 1_700_000_000_000,
        initialSeq = 40,
        values = listOf(JournalValue("network", "wifi", false), JournalValue("screen", "Initializing", true)),
        notInSessionCounts = listOf(JournalCount("network", 2)),
    )

    private fun change(seq: Long, value: String, attributes: List<JournalAttribute> = emptyList()) =
        JournalRecord.Change(seq, 1_700_000_000_001, "network", value, false, attributes)

    private fun describe(record: JournalRecord): String = when (record) {
        is JournalRecord.Open ->
            "open ${record.startTimeMs} ${record.initialSeq} " +
                record.values.joinToString { "${it.name}=${it.value}/${it.generated}" } + " " +
                record.notInSessionCounts.joinToString { "${it.name}:${it.count}" }
        is JournalRecord.Change ->
            "change ${record.seq} ${record.timeMs} ${record.name}=${record.value}/${record.generated} " +
                record.attributes.joinToString { "${it.key}:${it.value}" }
        is JournalRecord.LimitReached -> "limit ${record.stateName} ${record.limit} ${record.seq} ${record.timeMs}"
        is JournalRecord.Close ->
            "close ${record.lastSeq} ${record.refusedTotal} ${record.globalLimit} " +
                record.states.joinToString {
                    "${it.name}:${it.refused}:${it.drops}:${it.ownLimit}:${it.finalValue?.value}:${it.finalSeq}"
                }
        JournalRecord.Stop -> "stop"
    }
}
