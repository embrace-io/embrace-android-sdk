package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateValue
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
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

internal class JournalFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var file: File
    private lateinit var counts: MutableList<String>
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var worker: BackgroundWorker

    @Before
    fun setUp() {
        file = File(folder.root, JournalWriter.FILE_NAME)
        counts = mutableListOf()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        executor = BlockingScheduledExecutorService(FakeClock(), blockingMode = false)
        worker = BackgroundWorker(executor)
    }

    private fun open(seq: Long = 0) = OpenRecord(seq, 1000, emptyList(), emptyList())

    private fun change(seq: Long, value: String = "v$seq") = ChangeRecord(seq, 2000 + seq, "network", StateValue.of(value), emptyList())

    private fun writer(
        maxFileBytes: Long = JournalWriter.MAX_FILE_BYTES,
        maxRecordBytes: Int = JournalWriter.MAX_RECORD_BYTES,
        streams: JournalStreams = JournalStreams.Files,
    ) = JournalWriter({ file }, worker, { counts.add(it) }, errorHandler, {}, maxFileBytes, maxRecordBytes, streams)

    private fun read(): JournalReadResult = JournalReader(errorHandler).read(file)

    private fun readJournal(): ReadJournal = (read() as JournalReadResult.Read).journal

    @Test
    fun `records are read back in the order they were handed over`() {
        val w = writer()
        w.handOver(open(5))
        (6L..9L).forEach { w.handOver(change(it)) }
        w.handOver(LimitRecord("network", 100, 10, 3000))
        w.handOver(CloseRecord(10, 1, emptyList(), null))
        val journal = readJournal()
        assertEquals(5L, journal.open.seq)
        assertEquals(listOf(6L, 7L, 8L, 9L), journal.changes.map { it.seq })
        assertEquals(10L, journal.highestSeq())
        assertFalse(journal.cutShort)
        assertEquals(7L, w.appendedOrdinal)
    }

    @Test
    fun `a torn final record is ignored without an error and earlier records survive`() {
        val w = writer()
        w.handOver(open())
        (1L..3L).forEach { w.handOver(change(it)) }
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size - 3))
        val journal = readJournal()
        assertEquals(listOf(1L, 2L), journal.changes.map { it.seq })
        assertTrue(journal.cutShort)
        assertFalse(journal.showsStop)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a whole record that does not decode stops reading and is tracked as an error`() {
        val w = writer()
        w.handOver(open())
        w.handOver(change(1))
        FileOutputStream(file, true).use { it.write(byteArrayOf(2, 99, 0)) }
        w.handOver(change(2))
        val journal = readJournal()
        assertEquals(listOf(1L), journal.changes.map { it.seq })
        assertTrue(journal.decodeFailure)
        assertEquals(SdkErrorType.StateJournalDecodeFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `a change whose number does not follow the one before cuts the journal`() {
        val w = writer()
        w.handOver(open(3))
        w.handOver(change(4))
        w.handOver(change(4))
        w.handOver(change(6))
        val journal = readJournal()
        assertEquals(listOf(4L), journal.changes.map { it.seq })
        assertTrue(journal.outOfOrder)
        assertTrue(journal.cutShort)
    }

    @Test
    fun `files that are no journal and files that cannot be used are told apart`() {
        assertEquals(JournalReadResult.Absent, read())
        file.writeBytes(ByteArray(0))
        assertEquals(JournalReadResult.Absent, read())
        file.writeBytes(JournalCodec.HEADER)
        assertEquals(JournalReadResult.Absent, read())
        file.writeBytes(JournalCodec.HEADER.copyOf(3))
        assertEquals(JournalReadResult.Absent, read())
        file.writeBytes(JournalCodec.HEADER + JournalCodec.encode(open()).copyOf(2))
        assertEquals(JournalReadResult.Absent, read())

        file.writeBytes(byteArrayOf(9, 9, 9, 9, 9, 9, 9))
        assertEquals(JournalReadResult.Unusable, read())
        file.writeBytes(JournalCodec.MAGIC + byteArrayOf(2) + JournalCodec.encode(open()))
        assertEquals(JournalReadResult.Unusable, read())
        file.writeBytes(JournalCodec.HEADER + JournalCodec.encode(change(1)))
        assertEquals(JournalReadResult.Unusable, read())
    }

    @Test
    fun `reaching the file size limit appends a stop record and refuses everything after`() {
        val w = writer(maxFileBytes = 120)
        w.handOver(open())
        var seq = 1L
        while (!w.refusing && seq < 100) {
            w.handOver(change(seq++))
        }
        assertEquals(0L, w.handOver(change(seq)))
        val journal = readJournal()
        assertTrue(journal.stoppedByWriter)
        assertTrue(file.length() <= 120)
        assertEquals(listOf(StateCounter.JOURNAL_STOPPED), counts)
    }

    @Test
    fun `an oversized record ends the journal with a terminal marker`() {
        val w = writer(maxRecordBytes = 200)
        w.handOver(open())
        w.handOver(change(1))
        w.handOver(change(2, "x".repeat(500)))
        w.handOver(change(3))
        val journal = readJournal()
        assertEquals(listOf(1L), journal.changes.map { it.seq })
        assertTrue(journal.stoppedByWriter)
    }

    @Test
    fun `an opening over the record limit means the journal never starts`() {
        val w = writer(maxRecordBytes = 10)
        w.handOver(OpenRecord(1, 1000, listOf("network" to StateValue.of("x".repeat(100))), emptyList()))
        w.handOver(change(2))
        assertFalse(file.exists())
        assertEquals(JournalReadResult.Absent, read())
        assertEquals(listOf(StateCounter.JOURNAL_STOPPED), counts)
    }

    @Test
    fun `a partial write is truncated and followed by a terminal marker`() {
        val streams = FailingStreams(failAfterWrites = 2)
        val w = writer(streams = streams)
        w.handOver(open())
        w.handOver(change(1))
        w.handOver(change(2))
        w.handOver(change(3))
        val journal = readJournal()
        assertEquals(listOf(1L), journal.changes.map { it.seq })
        assertTrue(journal.stoppedByWriter)
        assertTrue(w.stopped)
    }

    @Test
    fun `an untruncatable tail leaves no terminal marker`() {
        val streams = FailingStreams(failAfterWrites = 2, truncateFails = true)
        val w = writer(streams = streams)
        w.handOver(open())
        w.handOver(change(1))
        w.handOver(change(2))
        val journal = readJournal()
        assertFalse(journal.stoppedByWriter)
        assertEquals(listOf(1L), journal.changes.map { it.seq })
    }

    @Test
    fun `an opening whose write fails leaves an empty file and no stop record`() {
        val streams = FailingStreams(failAfterWrites = 0)
        val w = writer(streams = streams)
        w.handOver(open())
        w.handOver(change(1))
        assertEquals(0L, file.length())
        assertEquals(JournalReadResult.Absent, read())
        assertEquals(listOf(StateCounter.JOURNAL_STOPPED), counts)
    }

    @Test
    fun `a worker that was shut down refuses the hand-over without throwing to the caller`() {
        val shutDown = Executors.newSingleThreadScheduledExecutor().apply { shutdownNow() }
        var told = 0
        val w = JournalWriter({ file }, BackgroundWorker(shutDown), { counts.add(it) }, errorHandler, { told++ })
        w.handOver(open())
        assertTrue(w.refusing)
        // nothing will ever append the record, so whatever waits on the journal is told it ended
        assertTrue(w.stopped)
        assertEquals(1, told)
        assertEquals(0L, w.handOver(change(1)))
        assertEquals(listOf(StateCounter.JOURNAL_STOPPED), counts)
    }

    @Test
    fun `a drain cut short by an exception still lets a later refused hand-over end the journal`() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        var told = 0
        val w = JournalWriter(
            { file },
            BackgroundWorker(executor),
            { counts.add(it) },
            FakeErrorHandler(throwOnSdkError = true),
            { told++ },
            streams = FailingStreams(failAfterWrites = 1),
        )
        w.handOver(open())
        w.handOver(change(1))
        executor.submit {}.get()
        assertFalse(w.stopped)
        executor.shutdownNow()
        w.handOver(change(2))
        assertTrue(w.stopped)
        assertTrue(told > 0)
    }

    @Test
    fun `a worker that throws as a record is handed to it does not reach the caller and stops the journal`() {
        val throwing = object : java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            override fun submit(task: Runnable): java.util.concurrent.Future<*> =
                throw java.util.concurrent.RejectedExecutionException("refused")
        }
        val w = JournalWriter({ file }, BackgroundWorker(throwing), { counts.add(it) }, errorHandler)
        w.handOver(open())
        assertTrue(w.refusing)
        assertEquals(0L, w.handOver(change(1)))
        assertFalse(file.exists())
        assertEquals(listOf(StateCounter.JOURNAL_STOPPED), counts)
        throwing.shutdownNow()
    }

    @Test
    fun `a change costs the same to write however many came before it`() {
        val first = JournalCodec.encode(ChangeRecord(1, 5000, "network", StateValue.of("wifi"), emptyList()))
        val thousandth = JournalCodec.encode(ChangeRecord(1000, 5000, "network", StateValue.of("wifi"), emptyList()))
        // zig-zag 1 is one byte and zig-zag 1000 is two, so only the number's width differs
        assertEquals(first.size + 1, thousandth.size)
        val w = writer()
        w.handOver(open())
        (1L..999L).forEach { w.handOver(change(it, "wifi")) }
        val before = file.readBytes()
        w.handOver(change(1000, "wifi"))
        val after = file.readBytes()
        assertArrayEquals(before, after.copyOf(before.size))
    }

    @Test
    fun `the change log span ids come from a hash of the part id`() {
        val partId = "0123456789ABCDEF0123456789ABCDEF"
        val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }
        val (traceId, spanId) = ChangeLogBuilder.idsFor(partId)
        assertEquals(hex.substring(0, 32), traceId)
        assertEquals(hex.substring(32, 48), spanId)
    }

    @Test
    fun `a closed journal builds a complete change log and a cut one a failed span`() {
        val sessionSpan = Span(
            traceId = "t",
            spanId = "s",
            startTimeNanos = 1_000_000,
            endTimeNanos = 9_000_000,
            attributes = listOf(
                Attribute("emb.session_part_id", "PART"),
                Attribute("emb.process_identifier", "proc"),
                Attribute("emb.user_session_id", "USER"),
            ),
        )
        val w = writer()
        w.handOver(OpenRecord(4, 1, listOf("screen-automatic" to StateValue.of("Initializing", true)), listOf("network" to 2)))
        w.handOver(change(5))
        w.handOver(LimitRecord("network", 1, 6, 10))
        w.handOver(
            CloseRecord(
                6,
                1,
                listOf(ClosedState("network", 1, 2, 1, StateValue.of("none"), 6)),
                null,
            ),
        )
        val complete = checkNotNull(ChangeLogBuilder.build(readJournal(), sessionSpan))
        val attrs = complete.attributes!!.associate { it.key to it.data }
        assertEquals(Span.Status.UNSET, complete.status)
        assertEquals("4", attrs[StateAttributes.INITIAL_SEQ])
        assertEquals("system", attrs[StateAttributes.INITIAL_VALUE_TYPE_PREFIX + "screen-automatic"])
        assertEquals("2", attrs[StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "network"])
        assertEquals("1", attrs[StateAttributes.DROPPED_CHANGES])
        assertEquals("3", attrs[StateAttributes.DROPPED_COUNT_PREFIX + "network"])
        assertEquals("1", attrs[StateAttributes.CHANGE_LIMIT_PREFIX + "network"])
        assertEquals("none", attrs[StateAttributes.FINAL_VALUE_PREFIX + "network"])
        assertEquals("6", attrs[StateAttributes.FINAL_SEQ_PREFIX + "network"])
        assertEquals("true", attrs["emb.private"])
        assertEquals("PART", attrs["emb.session_part_id"])
        assertNull(attrs[StateAttributes.TRUNCATED])
        assertEquals(listOf("emb-state-network"), complete.events!!.map { it.name })
        assertEquals(complete, ChangeLogBuilder.build(readJournal(), sessionSpan))

        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size - 2))
        val cut = checkNotNull(ChangeLogBuilder.build(readJournal(), sessionSpan))
        val cutAttrs = cut.attributes!!.associate { it.key to it.data }
        assertEquals(Span.Status.ERROR, cut.status)
        assertEquals("true", cutAttrs[StateAttributes.TRUNCATED])
        assertEquals("failure", cutAttrs["emb.error_code"])
        assertEquals("1", cutAttrs[StateAttributes.CHANGE_LIMIT_PREFIX + "network"])
        assertNull(cutAttrs[StateAttributes.DROPPED_CHANGES])
        assertNull(cutAttrs[StateAttributes.FINAL_VALUE_PREFIX + "network"])
    }

    /**
     * Streams whose write number [failAfterWrites] (counting from zero) fails part way; every other write succeeds.
     */
    private class FailingStreams(
        private val failAfterWrites: Int,
        private val truncateFails: Boolean = false,
    ) : JournalStreams {
        private var writes = 0

        override fun open(file: File, append: Boolean): OutputStream {
            val real = FileOutputStream(file, append)
            return object : OutputStream() {
                override fun write(b: Int) = real.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (writes++ == failAfterWrites) {
                        real.write(b, off, len / 2)
                        throw IOException("disk full")
                    }
                    real.write(b, off, len)
                }

                override fun flush() = real.flush()
                override fun close() = real.close()
            }
        }

        override fun truncate(file: File, length: Long) {
            if (truncateFails) throw IOException("cannot cut")
            JournalStreams.Files.truncate(file, length)
        }
    }
}
