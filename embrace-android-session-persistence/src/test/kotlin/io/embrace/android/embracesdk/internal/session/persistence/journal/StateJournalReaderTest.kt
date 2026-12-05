package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Absent
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Reason
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

internal class StateJournalReaderTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val codec = JournalCodec()
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var file: File

    private val version = byteArrayOf(0x08, 0x01)
    private val opening = JournalRecord.Opening("process-1", 10, 1_000, emptyList(), emptyList())

    @Before
    fun setUp() {
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        file = File(tempFolder.newFolder("part"), STATE_JOURNAL_FILE_NAME)
    }

    @Test
    fun `a missing, empty or version only file is no journal and is not counted or tracked`() {
        assertEquals(Absent, read())
        file.writeBytes(ByteArray(0))
        assertEquals(Absent, read())
        file.writeBytes(version)
        assertEquals(Absent, read())
        assertNothingTracked()
    }

    @Test
    fun `file ending inside the version frame counts as missing`() {
        file.writeBytes(byteArrayOf(0x08))
        assertEquals(Absent, read())
        file.writeBytes(byteArrayOf(0x88.toByte()))
        assertEquals(Absent, read())
        // the longer form of the version 1 that protobuf allows, cut short
        file.writeBytes(byteArrayOf(0x08, 0x81.toByte()))
        assertEquals(Absent, read())
        assertNothingTracked()
    }

    @Test
    fun `short bytes that cannot begin a version frame read as an unversioned journal`() {
        file.writeBytes(byteArrayOf(0xFF.toByte()))
        assertUnusable(Reason.NO_VERSION)
        file.writeBytes(byteArrayOf(0x88.toByte(), 0x81.toByte()))
        assertUnusable(Reason.NO_VERSION)
        assertNothingTracked()
    }

    @Test
    fun `a stated length too large to add to the position stops the reading as a record cut short`() {
        val hugeLength = byteArrayOf(0x12) + varint(Long.MAX_VALUE - 1)
        file.writeBytes(version + frame(opening) + frame(change(11)) + hugeLength + frame(change(12)))
        val journal = readable()
        assertEquals(listOf(11L), journal.changes.map { it.seq })
        assertNothingTracked()
    }

    @Test
    fun `a first record stated too large to add to the position is one the file ends inside`() {
        file.writeBytes(version + byteArrayOf(0x12) + varint(Long.MAX_VALUE - 1))
        assertEquals(Absent, read())
        assertNothingTracked()
    }

    @Test
    fun `a version written in its longer form reads`() {
        file.writeBytes(byteArrayOf(0x08, 0x81.toByte(), 0x00) + frame(opening))
        assertNotNull(readable())
    }

    @Test
    fun `truncation inside the opening record means no journal`() {
        val first = frame(opening)
        file.writeBytes(version + first.copyOf(first.size - 2))
        assertEquals(Absent, read())
        assertNothingTracked()
    }

    @Test
    fun `a journal of another version is left unread and not tracked`() {
        file.writeBytes(byteArrayOf(0x08, 0x02) + frame(opening))
        assertUnusable(Reason.UNSUPPORTED_VERSION)
        assertNothingTracked()
    }

    @Test
    fun `records with no version before them are left unread and not tracked`() {
        file.writeBytes(frame(opening))
        assertUnusable(Reason.NO_VERSION)
        file.writeBytes(byteArrayOf(0x12))
        assertUnusable(Reason.NO_VERSION)
        file.writeBytes(ByteArray(11) { 0xFF.toByte() })
        assertUnusable(Reason.NO_VERSION)
        assertNothingTracked()
    }

    @Test
    fun `a first record that is not an opening is left unread and not tracked`() {
        file.writeBytes(version + frame(change(11)))
        assertUnusable(Reason.NOT_OPENING)
        assertNothingTracked()
    }

    @Test
    fun `undecodable opening makes the journal unusable and is reported`() {
        file.writeBytes(version + byteArrayOf(0x12, 0x03, 0x0A, 0x05, 0x01))
        assertUnusable(Reason.UNDECODABLE_FIRST_RECORD)
        file.writeBytes(version + byteArrayOf(0x12, 0x00))
        assertUnusable(Reason.UNDECODABLE_FIRST_RECORD)
        file.writeBytes(version + version + frame(opening))
        assertUnusable(Reason.UNDECODABLE_FIRST_RECORD)
        file.writeBytes(version + byteArrayOf(0x38, 0x01) + frame(opening))
        assertUnusable(Reason.UNDECODABLE_FIRST_RECORD)
        assertTracked(List(4) { SdkErrorType.StateJournalDecodeFail })
    }

    @Test
    fun `undecodable later record is skipped and reading continues`() {
        file.writeBytes(version + frame(opening) + byteArrayOf(0x12, 0x02, 0x0A, 0x7F) + frame(change(11)))
        assertEquals(listOf(11L), readable().changes.map { it.seq })
        assertTracked(listOf(SdkErrorType.StateJournalDecodeFail))
    }

    @Test
    fun `unknown frames and extra version frames are skipped`() {
        file.writeBytes(version + frame(opening) + byteArrayOf(0x38, 0x05) + version + frame(change(11)))
        assertEquals(listOf(11L), readable().changes.map { it.seq })
        assertTracked(List(2) { SdkErrorType.StateJournalUnknownFrameFail })
    }

    @Test
    fun `non-increasing seq is skipped and later records compare to the last accepted one`() {
        file.writeBytes(version + frame(opening) + frame(change(12)) + frame(change(11)) + frame(change(12)) + frame(change(13)))
        assertEquals(listOf(12L, 13L), readable().changes.map { it.seq })
        assertTracked(List(2) { SdkErrorType.StateJournalOutOfOrderFail })
    }

    @Test
    fun `first change must have a higher sequence than the opening`() {
        file.writeBytes(version + frame(opening) + frame(change(10)) + frame(change(11)))
        assertEquals(listOf(11L), readable().changes.map { it.seq })
        assertTracked(listOf(SdkErrorType.StateJournalOutOfOrderFail))
    }

    @Test
    fun `duplicate opening record counts as undecodable`() {
        file.writeBytes(version + frame(opening) + frame(opening) + frame(change(11)))
        assertEquals(listOf(11L), readable().changes.map { it.seq })
        assertTracked(listOf(SdkErrorType.StateJournalDecodeFail))
    }

    @Test
    fun `oversized record by declared length is skipped and reported`() {
        val big = frame(change(11, text = "x".repeat(200)))
        file.writeBytes(version + frame(opening) + big + frame(change(12)))
        val journal = readable(maxRecordBytes = 100)
        assertEquals(listOf(12L), journal.changes.map { it.seq })
        assertTracked(listOf(SdkErrorType.StateJournalDecodeFail))
    }

    @Test
    fun `oversized frame truncated by EOF ends the read without an error report`() {
        val big = frame(change(11, text = "x".repeat(200)))
        file.writeBytes(version + frame(opening) + big.copyOf(150))
        val journal = readable(maxRecordBytes = 100)
        assertTrue(journal.changes.isEmpty())
        assertFalse(journal.showsStopped)
        assertNothingTracked()
    }

    @Test
    fun `a frame whose end cannot be found stops the reading as a failed read and is tracked`() {
        val negativeLength = byteArrayOf(0x12) + ByteArray(9) { 0xFF.toByte() } + byteArrayOf(0x01)
        file.writeBytes(version + frame(opening) + frame(change(11)) + negativeLength + frame(change(12)))
        val journal = readable()
        assertEquals(listOf(11L), journal.changes.map { it.seq })
        assertTrue(journal.failedPartWay)
        assertTrue(journal.showsStopped)
        assertTracked(listOf(SdkErrorType.StateJournalDecodeFail))
    }

    @Test
    fun `invalid field number makes the frame boundary unknown`() {
        file.writeBytes(version + frame(opening) + byteArrayOf(0x02, 0x00))
        assertTrue(readable().failedPartWay)
        assertTracked(listOf(SdkErrorType.StateJournalDecodeFail))
    }

    @Test
    fun `truncated final frame keeps prior records and reports no error`() {
        val last = frame(change(12))
        file.writeBytes(version + frame(opening) + frame(change(11)) + last.copyOf(last.size - 1))
        val journal = readable()
        assertEquals(listOf(11L), journal.changes.map { it.seq })
        assertNull(journal.close)
        assertFalse(journal.showsStopped)
        assertNothingTracked()
    }

    @Test
    fun `trailing bytes past a terminal record are skipped`() {
        val close = JournalRecord.Close(11, 0, emptyList(), null)
        file.writeBytes(version + frame(opening) + frame(change(11)) + frame(close) + frame(change(12)))
        assertEquals(listOf(11L), readable().changes.map { it.seq })
        file.writeBytes(version + frame(opening) + frame(change(11)) + frame(JournalRecord.Stop) + frame(change(12)))
        val stopped = readable()
        assertEquals(listOf(11L), stopped.changes.map { it.seq })
        assertTrue(stopped.showsStopped)
        assertFalse(stopped.failedPartWay)
    }

    @Test
    fun `a directory at the journal path counts as missing`() {
        file.mkdirs()
        assertEquals(Absent, read())
    }

    @Test
    fun `a read error after the opening keeps earlier records and flags the journal as stopped`() {
        val prefix = version + frame(opening) + frame(change(11))
        file.writeBytes(prefix + frame(change(12)))
        val journal = (reader(failAfter = prefix.size + 2).read(file) as JournalReadOutcome.Readable).journal
        assertEquals(listOf(11L), journal.changes.map { it.seq })
        assertTrue(journal.failedPartWay)
        assertTrue(journal.showsStopped)
        assertNothingTracked()
    }

    @Test
    fun `IO error inside the first frame marks the journal unreadable without an error report`() {
        file.writeBytes(version + frame(opening))
        val outcome = reader(failAfter = version.size + 2).read(file)
        assertEquals(Reason.READ_FAILED, (outcome as JournalReadOutcome.Unusable).reason)
        assertNothingTracked()
    }

    @Test
    fun `frames past the file size cap are ignored without reporting`() {
        val head = version + frame(opening) + frame(change(11))
        file.writeBytes(head + frame(change(12)))
        val reader = StateJournalReader(errorHandler, maxBytes = head.size.toLong() + 3)
        val journal = (reader.read(file) as JournalReadOutcome.Readable).journal
        assertEquals(listOf(11L), journal.changes.map { it.seq })
        assertNothingTracked()
    }

    private fun frame(record: JournalRecord) = codec.recordFrame(record)

    private fun varint(value: Long): ByteArray {
        val bytes = mutableListOf<Byte>()
        var rest = value
        while (rest and 0x7fL.inv() != 0L) {
            bytes.add(((rest and 0x7f) or 0x80).toByte())
            rest = rest ushr 7
        }
        bytes.add(rest.toByte())
        return bytes.toByteArray()
    }

    private fun change(seq: Long, text: String = "wifi") =
        JournalRecord.Change(seq, 1_000 + seq, "network", StateValue(text, false), emptyMap())

    private fun read(): JournalReadOutcome = StateJournalReader(errorHandler).read(file)

    private fun readable(maxRecordBytes: Long = 1024L * 1024): ReadJournal =
        (StateJournalReader(errorHandler, maxRecordBytes = maxRecordBytes).read(file) as JournalReadOutcome.Readable).journal

    private fun reader(failAfter: Int) = StateJournalReader(
        errorHandler = errorHandler,
        openStream = { FailingStream(FileInputStream(it), failAfter) },
    )

    private fun assertUnusable(reason: Reason) {
        assertEquals(reason, (read() as JournalReadOutcome.Unusable).reason)
    }

    private fun assertNothingTracked() {
        assertTrue(errorHandler.sdkErrorMessages.map { it.msg }.toString(), errorHandler.sdkErrorMessages.isEmpty())
    }

    private fun assertTracked(types: List<SdkErrorType>) {
        assertEquals(types.map { it.toString() }, errorHandler.sdkErrorMessages.map { it.msg })
    }

    /**
     * Reads through a real file and fails with an error once [failAfter] bytes have been read.
     */
    private class FailingStream(delegate: InputStream, private val failAfter: Int) : FilterInputStream(delegate) {
        private var read = 0

        override fun read(): Int {
            if (read >= failAfter) throw IOException("Injected read failure")
            return super.read().also { if (it >= 0) read++ }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (read >= failAfter) throw IOException("Injected read failure")
            val count = super.read(b, off, minOf(len, failAfter - read))
            if (count > 0) read += count
            return count
        }
    }
}
