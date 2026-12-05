package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartFile
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartSource
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

internal class StateJournalReaderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var partDir: File
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var reader: StateJournalReader

    @Before
    fun setUp() {
        partDir = folder.newFolder("part")
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        reader = StateJournalReader(errorHandler, maxBytes = 4096, maxRecordBytes = 512)
    }

    @Test
    fun `a journal that was closed reads back whole`() {
        write(
            opening(sequence = 7, values = mapOf("network" to value("wifi"), "screen" to value("Initializing", generated = true))),
            change(8, name = "screen", text = "Home", attributes = mapOf("frames" to "3")),
            limit("network", 100, 9),
            change(10, name = "screen", text = "Cart"),
            close(
                lastSequence = 10,
                refusedChanges = 1,
                tallies = listOf(StateTally("network", 1, 2, ownLimit = 100, finalValue = value("none"), finalSequence = 9)),
            ),
        )

        val contents = contents()
        assertEquals(JOURNAL_PROCESS_ID, contents.processIdentifier)
        assertEquals(7L, contents.opening.sequence)
        assertEquals(listOf("wifi", "Initializing"), contents.opening.values.map { it.text })
        assertEquals(listOf(8L, 10L), contents.changes.map { it.sequence })
        assertEquals("frames", contents.changes.first().attributes.single().key)
        assertEquals("network", contents.limits.single().name)
        assertEquals(10L, contents.close?.last_sequence)
        assertEquals("none", contents.close?.tallies?.single()?.final_text)
        assertFalse(contents.showsStop)
        assertEquals(10L, contents.highestSequence)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `a record torn by a kill is tolerated and the earlier records are kept`() {
        write(opening(), change(1), change(2), change(3))
        val file = journalFile(partDir)
        file.writeBytes(file.readBytes().copyOf(file.length().toInt() - 4))

        val read = read() as StateJournalReadResult.Read
        assertEquals(listOf(1L, 2L), read.contents.changes.map { it.sequence })
        assertNull(read.contents.close)
        assertFalse(read.readFailed)
        assertFalse(read.contents.showsStop)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `what a kill leaves as a journal begins is no journal`() {
        val version = StateJournalWriter.VERSION_HEADER
        val firstRecord = opening(values = mapOf("network" to value("wifi"))).toFrame()

        assertSame(StateJournalReadResult.NoJournal, read())
        listOf(
            ByteArray(0),
            byteArrayOf(0x08),
            // a version in a longer form than a writer gives it, ending inside that form
            byteArrayOf(0x08, 0x81.toByte()),
            // the version's key itself in a longer form, ending inside it
            byteArrayOf(0x88.toByte()),
            byteArrayOf(0x88.toByte(), 0x80.toByte()),
            version,
            version + firstRecord.copyOf(1),
            version + firstRecord.copyOf(firstRecord.size - 1),
        ).forEach { bytes ->
            journalFile(partDir).writeBytes(bytes)
            assertSame(bytes.contentToString(), StateJournalReadResult.NoJournal, read())
        }
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `a directory named like the journal is no journal`() {
        assertTrue(journalFile(partDir).mkdir())

        assertSame(StateJournalReadResult.NoJournal, read())
    }

    @Test
    fun `a file deleted after the existence check but ahead of opening is no journal`() {
        val source = object : SessionPartSource {
            override fun exists(file: SessionPartFile) = true
            override fun open(file: SessionPartFile): BufferedSource = throw IOException("gone")
            override fun sizeBytes(file: SessionPartFile) = 10L
        }

        assertSame(StateJournalReadResult.NoJournal, reader.read(source))
    }

    @Test
    fun `a journal of another version or with no version before its records cannot be used and is not tracked`() {
        val firstRecord = opening().toFrame()
        listOf(
            byteArrayOf(0x08, 0x02) + firstRecord, // a later version
            byteArrayOf(0x08, 0x00) + firstRecord, // version 0
            firstRecord, // a record where the version belongs
            byteArrayOf(0x10, 0x01) + firstRecord, // another field where the version belongs
            byteArrayOf(0x00, 0x01) + firstRecord, // bytes that are not protobuf
            byteArrayOf(0x0D, 1, 2, 3, 4) + firstRecord, // a fixed-width frame
            firstRecord.copyOf(firstRecord.size - 1), // a record with no version, ending part way
            byteArrayOf(0x10), // another field's key and nothing after it
            byteArrayOf(0x09, 1, 2), // a fixed-width frame ending part way
            byteArrayOf(0x88.toByte(), 0x81.toByte()), // a key in a longer form that is not the version's
        ).forEach { bytes ->
            journalFile(partDir).writeBytes(bytes)
            assertSame(bytes.contentToString(), StateJournalReadResult.Unusable, read())
        }
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `an undecodable first record makes the journal unusable and is tracked`() {
        val version = StateJournalWriter.VERSION_HEADER
        listOf(
            version + frame(byteArrayOf(0x0A, 0x05, 1)), // an opening whose bytes end early
            version + frame(byteArrayOf(0x38, 0x01)), // a record of no kind this version knows
            version + frame(ByteArray(0)), // a record with nothing in it
            version + version + opening().toFrame(), // the version field repeated in the opening's position
            version + byteArrayOf(0x12, 0x80.toByte(), 0x08) + ByteArray(1024), // larger than a single record may be
            version + byteArrayOf(0x00, 0x01), // bytes that are not protobuf
        ).forEachIndexed { index, bytes ->
            journalFile(partDir).writeBytes(bytes)
            assertSame("case $index", StateJournalReadResult.Unusable, read())
            assertEquals("case $index", index + 1, errors().size)
        }
        assertTrue(errors().all { it == SdkErrorType.StateJournalDecodeFail.toString() })
    }

    @Test
    fun `a first record that is a different known kind makes the journal unusable and is not tracked`() {
        write(change(1), change(2))

        assertSame(StateJournalReadResult.Unusable, read())
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `a read fault inside the first record makes the journal unusable and is not tracked`() {
        write(opening(values = mapOf("network" to value("wifi"))), change(1))

        assertSame(StateJournalReadResult.Unusable, reader.read(failingAfter(4)))
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `an unusable record later than the first is skipped by itself while the others are read`() {
        val bytes = StateJournalWriter.VERSION_HEADER +
            opening(sequence = 5).toFrame() +
            change(6).toFrame() +
            frame(byteArrayOf(0x12, 0x05, 1)) + // a change whose bytes end early
            change(7).toFrame() +
            StateJournalWriter.VERSION_HEADER + // a second version frame
            change(8).toFrame() +
            change(8, text = "again").toFrame() + // a number that is not above the last one kept
            change(3).toFrame() +
            opening(sequence = 9).toFrame() + // a second opening
            byteArrayOf(0x12, 0x80.toByte(), 0x08) + ByteArray(1024) + // larger than a single record may be
            change(11).toFrame() +
            close(lastSequence = 11).toFrame()
        journalFile(partDir).writeBytes(bytes)
        reader = StateJournalReader(errorHandler, maxBytes = 1 shl 20, maxRecordBytes = 512)

        val read = read() as StateJournalReadResult.Read
        assertEquals(listOf(6L, 7L, 8L, 11L), read.contents.changes.map { it.sequence })
        assertEquals("wifi", read.contents.changes[2].text)
        assertEquals(11L, read.contents.close?.last_sequence)
        assertFalse(read.readFailed)
        assertFalse(read.contents.showsStop)
        assertEquals(
            listOf(
                SdkErrorType.StateJournalDecodeFail,
                SdkErrorType.StateJournalUnknownFrameFail,
                SdkErrorType.StateJournalOutOfOrderFail,
                SdkErrorType.StateJournalOutOfOrderFail,
                SdkErrorType.StateJournalDecodeFail,
                SdkErrorType.StateJournalDecodeFail,
            ).map(Any::toString),
            errors(),
        )
    }

    @Test
    fun `a dropped change leaves a gap that nothing in the journal explains`() {
        val bytes = StateJournalWriter.VERSION_HEADER +
            opening(sequence = 0).toFrame() +
            change(1, name = "network", text = "wifi").toFrame() +
            frame(byteArrayOf(0x12, 0x05, 1)) +
            change(3, name = "screen", text = "Home").toFrame() +
            close(lastSequence = 3).toFrame()
        journalFile(partDir).writeBytes(bytes)

        val contents = contents()
        assertEquals(listOf(1L, 3L), contents.changes.map { it.sequence })
        assertTrue(contents.limits.isEmpty())
        assertEquals(0, contents.close?.refused_changes)
        assertFalse(contents.showsStop)
        assertEquals(listOf(SdkErrorType.StateJournalDecodeFail.toString()), errors())
    }

    @Test
    fun `a limit record and a close come back exactly as stored`() {
        write(
            opening(sequence = 5),
            change(6),
            limit("network", -1, 2),
            limit("network", 3, 7),
            close(lastSequence = 1),
        )

        val contents = contents()
        assertEquals(listOf(-1, 3), contents.limits.map { it.limit })
        assertEquals(1L, contents.close?.last_sequence)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `anything that follows a closing or a stopping record is ignored`() {
        write(opening(), change(1), close(lastSequence = 1), change(2))
        assertEquals(listOf(1L), contents().changes.map { it.sequence })

        journalFile(partDir).writeBytes(
            StateJournalWriter.VERSION_HEADER + opening().toFrame() + change(1).toFrame() +
                StateJournalWriter.STOP_FRAME + change(2).toFrame() + byteArrayOf(0x00, 0x00),
        )
        val stopped = contents()
        assertEquals(listOf(1L), stopped.changes.map { it.sequence })
        assertTrue(stopped.showsStop)
        assertNull(stopped.close)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `bytes with no frame end stop the read which is tracked and the journal reads as stopped`() {
        journalFile(partDir).writeBytes(
            StateJournalWriter.VERSION_HEADER + opening().toFrame() + change(1).toFrame() +
                byteArrayOf(0x00, 0x00) + change(2).toFrame(),
        )

        val read = read() as StateJournalReadResult.Read
        assertEquals(listOf(1L), read.contents.changes.map { it.sequence })
        assertTrue(read.readFailed)
        assertTrue(read.contents.showsStop)
        assertEquals(listOf(SdkErrorType.StateJournalDecodeFail.toString()), errors())
    }

    @Test
    fun `a read that fails after the first record keeps what came before and is not tracked`() {
        write(opening(), change(1), change(2), change(3))
        val failAt = StateJournalWriter.VERSION_HEADER.size + opening().toFrame().size + change(1).toFrame().size + 3

        val read = reader.read(failingAfter(failAt)) as StateJournalReadResult.Read
        assertEquals(listOf(1L), read.contents.changes.map { it.sequence })
        assertTrue(read.readFailed)
        assertTrue(read.contents.showsStop)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `a journal file above the size limit is read as far as the final frame within the limit`() {
        write(opening(), change(1), change(2), change(3))
        val limit = journalFile(partDir).length() - 1
        reader = StateJournalReader(errorHandler, maxBytes = limit, maxRecordBytes = 512)

        val read = read() as StateJournalReadResult.Read
        assertEquals(listOf(1L, 2L), read.contents.changes.map { it.sequence })
        assertFalse(read.readFailed)
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `the reader takes back what the writer left when its write failed part way`() {
        val file = FakeStateJournalFile(journalFile(partDir))
        val writer = journalWriter(partDir, fileSource = { file })
        writer.append(opening(), null)
        writer.append(change(1), null)
        file.failNextAppendAfter = 5
        writer.append(change(2), null)

        val contents = contents()
        assertEquals(listOf(1L), contents.changes.map { it.sequence })
        assertTrue(contents.showsStop)
    }

    private fun write(vararg records: StateJournalRecord) {
        val writer = journalWriter(partDir)
        records.forEach { writer.append(it, null) }
        writer.close()
    }

    /**
     * [record] framed as a record of the journal's file.
     */
    private fun frame(record: ByteArray): ByteArray = byteArrayOf(0x12, record.size.toByte()) + record

    private fun read(): StateJournalReadResult = reader.read(partSource(partDir))

    private fun contents(): StateJournalContents = (read() as StateJournalReadResult.Read).contents

    private fun errors(): List<String> = errorHandler.sdkErrorMessages.map { it.msg }

    /**
     * The journal on disk, read through a source that fails once [limit] bytes have been served.
     */
    private fun failingAfter(limit: Int): SessionPartSource = object : SessionPartSource {
        override fun exists(file: SessionPartFile) = true

        override fun open(file: SessionPartFile): BufferedSource {
            val bytes = Buffer().write(journalFile(partDir).readBytes())
            val failing = object : ForwardingSource(bytes) {
                private var served = 0L

                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (served >= limit) {
                        throw IOException("read")
                    }
                    val read = super.read(sink, minOf(byteCount, limit - served))
                    served += read
                    return read
                }
            }
            return (failing as Source).buffer()
        }

        override fun sizeBytes(file: SessionPartFile) = journalFile(partDir).length()
    }
}
