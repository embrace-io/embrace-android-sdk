package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.JournalStateSummary
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordSettlement
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class StateJournalWriterAndReaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val clock = FakeClock(1_700_000_000_000L)
    private val directory = SessionPartDirectory(
        timestamp = 1_700_000_000_000L,
        uuid = "11111111111111111111111111111111",
        userSessionId = "22222222222222222222222222222222",
        sessionPartId = "33333333333333333333333333333333",
    )

    private fun setupPartDir(): Pair<File, SessionPartWriteTarget> {
        val sessionsDir = tempFolder.newFolder("sessions_${System.nanoTime()}")
        val partDir = File(sessionsDir, directory.dirName).apply { mkdirs() }
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }
        return partDir to target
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

    @Test
    fun `writer and reader round trip open changes limits and close on real files`() {
        val (partDir, target) = setupPartDir()
        val errorHandler = FakeErrorHandler(throwOnSdkError = true)
        val telemetry = FakeInternalTelemetryService()
        val writer = StateJournalWriter(target, directWorker(), errorHandler, telemetry)

        val h1 = checkNotNull(
            writer.enqueueOpen(
                JournalOpenData(
                    processIdentifier = "proc-abc",
                    initialSeq = 5L,
                    partStartTimeMs = 1_700_000_000_000L,
                    initialValues = listOf(StateEntry("network", "wifi", false)),
                    notInSessionCounts = mapOf("network" to 2),
                ),
            ),
        )
        val h2 = checkNotNull(
            writer.enqueueChange(
                JournalChangeData(
                    seq = 6L,
                    timestampMs = 1_700_000_001_000L,
                    stateName = "network",
                    newValue = "none",
                    isSystem = false,
                    attributes = mapOf("k" to "v"),
                ),
            ),
        )
        val h3 = checkNotNull(
            writer.enqueueLimit(
                JournalLimitData(
                    stateName = "network",
                    limitValue = 100,
                    seq = 7L,
                    timestampMs = 1_700_000_002_000L,
                ),
            ),
        )
        val h4 = checkNotNull(
            writer.enqueueClose(
                JournalCloseData(
                    lastSeq = 8L,
                    totalRefused = 2,
                    globalLimit = null,
                    stateSummaries = listOf(
                        JournalStateSummary(
                            name = "network",
                            refusedCount = 2,
                            reportedDropCount = 1,
                            stateLimit = 100,
                            finalValue = "wan",
                            finalIsSystem = false,
                            finalSeq = 8L,
                        ),
                    ),
                ),
            ),
        )
        writer.closeFile()

        assertEquals(StateJournalRecordSettlement.WRITTEN, h1.settlement)
        assertEquals(StateJournalRecordSettlement.WRITTEN, h2.settlement)
        assertEquals(StateJournalRecordSettlement.WRITTEN, h3.settlement)
        assertEquals(StateJournalRecordSettlement.WRITTEN, h4.settlement)

        val result = StateJournalReader(errorHandler).read(FileSessionPartSource(partDir))
        assertTrue(result is StateJournalReadResult.Read)
        val journal = (result as StateJournalReadResult.Read).journal
        assertFalse(result.readErrorMidLaterRecord)
        assertFalse(journal.isTruncated)
        assertEquals("proc-abc", journal.open.processIdentifier)
        assertEquals(5L, journal.open.initialSeq)
        assertEquals(mapOf("network" to 2), journal.open.notInSessionCounts)
        assertEquals(1, journal.changes.size)
        assertEquals(6L, journal.changes[0].seq)
        assertEquals(mapOf("k" to "v"), journal.changes[0].attributes)
        assertEquals(1, journal.limits.size)
        assertEquals(8L, journal.highestSeq)
        assertEquals(setOf("network"), journal.staleStates)
        assertEquals("none", journal.latestValues.single().value)
    }

    @Test
    fun `append record length grows only by varint width between 1st and 1000th change`() {
        val (partDir, target) = setupPartDir()
        val errorHandler = FakeErrorHandler(throwOnSdkError = true)
        val telemetry = FakeInternalTelemetryService()
        val writer = StateJournalWriter(target, directWorker(), errorHandler, telemetry)
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)

        writer.enqueueOpen(
            JournalOpenData(
                processIdentifier = "proc-1",
                initialSeq = 0L,
                partStartTimeMs = 1_700_000_000_000L,
                initialValues = emptyList(),
                notInSessionCounts = emptyMap(),
            ),
        )
        val beforeFirst = file.length()
        writer.enqueueChange(
            JournalChangeData(1L, 1_700_000_000_100L, "network", "wifi", false, emptyMap()),
        )
        val firstRecordLen = file.length() - beforeFirst

        for (seq in 2L..999L) {
            writer.enqueueChange(
                JournalChangeData(seq, 1_700_000_000_100L, "network", "wifi", false, emptyMap()),
            )
        }
        val beforeThousandth = file.length()
        writer.enqueueChange(
            JournalChangeData(1000L, 1_700_000_000_100L, "network", "wifi", false, emptyMap()),
        )
        val thousandthRecordLen = file.length() - beforeThousandth
        writer.closeFile()

        // seq=1 takes 1 varint byte, seq=1000 takes 2 varint bytes (outer length stays 1 byte).
        assertEquals(firstRecordLen + 1L, thousandthRecordLen)
    }

    @Test
    fun `missing empty version only and torn first record read as absent without error`() {
        val (partDir, _) = setupPartDir()
        val errorHandler = FakeErrorHandler(throwOnSdkError = true)
        val reader = StateJournalReader(errorHandler)
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)

        // Missing
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent)

        // Empty
        file.writeBytes(byteArrayOf())
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent)

        // Cut short inside version header (canonical and overlong forms accepted by the reader)
        for (truncatedVersion in listOf(
            byteArrayOf(0x08),
            byteArrayOf(0x08, 0x81.toByte()),
            byteArrayOf(0x88.toByte()),
            byteArrayOf(0x88.toByte(), 0x80.toByte()),
            byteArrayOf(0x88.toByte(), 0x00),
            byteArrayOf(0x88.toByte(), 0x00, 0x81.toByte()),
        )) {
            file.writeBytes(truncatedVersion)
            assertTrue(
                "Expected Absent for ${truncatedVersion.toList()}",
                reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent,
            )
        }

        // Complete overlong version header followed by valid opening is accepted as version 1
        val validOpen = ProtoFrameReader.encodeLengthDelimitedFrame(
            STATE_JOURNAL_RECORD_TAG,
            StateJournalRecord.ADAPTER.encode(
                StateJournalRecord(
                    opening = StateJournalOpen(
                        process_identifier = "proc",
                        initial_seq = 0L,
                        part_start_time_ms = 100L,
                    ),
                ),
            ),
        )
        file.writeBytes(byteArrayOf(0x88.toByte(), 0x00, 0x81.toByte(), 0x00) + validOpen)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Read)

        // Version only
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent)

        // Torn first record
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER + validOpen.copyOf(validOpen.size - 2))
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `unusable first frames follow decode tracking rules`() {
        val (partDir, _) = setupPartDir()
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        val readerErrors = FakeErrorHandler(throwOnSdkError = false)
        val reader = StateJournalReader(readerErrors)

        // Unsupported version -> Unusable, not tracked
        file.writeBytes(byteArrayOf(0x08, 0x02))
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable)
        assertTrue(readerErrors.sdkErrorMessages.isEmpty())

        // Non-version or malformed leading bytes (including key prefixes that cannot end as the version key) -> Unusable, not tracked
        val overTenByteAtStart = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00,
        )
        val overMaxFieldAtStart = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10, 0x00)
        for (invalidStart in listOf(
            byteArrayOf(0x12),
            byteArrayOf(0x12, 0x05, 0x01),
            byteArrayOf(0x09),
            byteArrayOf(0x10),
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0x88.toByte(), 0x81.toByte()),
            byteArrayOf(0x00),
            byteArrayOf(0x0B),
            overTenByteAtStart,
            overMaxFieldAtStart,
        )) {
            file.writeBytes(invalidStart)
            assertTrue(
                "Expected Unusable for ${invalidStart.toList()}",
                reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable,
            )
            assertTrue(readerErrors.sdkErrorMessages.isEmpty())
        }

        // Missing version before record -> Unusable, not tracked
        val openFrame = encodeRecord(
            StateJournalRecord(opening = StateJournalOpen(process_identifier = "p", initial_seq = 0L)),
        )
        file.writeBytes(openFrame)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable)
        assertTrue(readerErrors.sdkErrorMessages.isEmpty())

        // First record is another known kind (change) -> Unusable, not tracked
        val changeFrame = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 1L, state_name = "network", new_value = "wifi")),
        )
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER + changeFrame)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable)
        assertTrue(readerErrors.sdkErrorMessages.isEmpty())

        // Second version frame where first record belongs -> Unusable AND tracked as decode error
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER + STATE_JOURNAL_VERSION_HEADER)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable)
        assertEquals(1, readerErrors.sdkErrorMessages.size)
        assertEquals(SdkErrorType.StateJournalDecodeFail.toString(), readerErrors.sdkErrorMessages[0].msg)

        // First record undecodable -> Unusable AND tracked
        val corruptRecord = byteArrayOf(0x12, 0x01, 0x0E)
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER + corruptRecord)
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Unusable)
        assertEquals(2, readerErrors.sdkErrorMessages.size)
    }

    @Test
    fun `reader drops corrupt unknown oversized and out of order records after opening and continues`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val reader = StateJournalReader(errorHandler, maxFileBytes = 10_000L, maxRecordBytes = 64L)

        val openFrame = encodeRecord(
            StateJournalRecord(opening = StateJournalOpen(process_identifier = "proc", initial_seq = 10L)),
        )
        val c1 = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 11L, timestamp_ms = 100L, state_name = "network", new_value = "wifi")),
        )
        val corruptFrame = byteArrayOf(0x12, 0x01, 0x0E)
        val unknownFrame = byteArrayOf(0x18, 0x01) // tag 3 varint
        val secondVersionFrame = STATE_JOURNAL_VERSION_HEADER
        val secondOpenFrame = openFrame
        val outOfOrder = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 11L, timestamp_ms = 101L, state_name = "network", new_value = "bad")),
        )
        val oversized = encodeRecord(
            StateJournalRecord(
                change = StateJournalChange(
                    seq = 12L,
                    timestamp_ms = 102L,
                    state_name = "network",
                    new_value = "x".repeat(80),
                ),
            ),
        )
        val c2 = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 13L, timestamp_ms = 103L, state_name = "network", new_value = "wan")),
        )
        val close = encodeRecord(StateJournalRecord(close = StateJournalClose(last_seq = 13L)))
        val trailingGarbage = byteArrayOf(0x0E, 0x0E, 0x0E)

        val allBytes = STATE_JOURNAL_VERSION_HEADER +
            openFrame + c1 + corruptFrame + unknownFrame + secondVersionFrame +
            secondOpenFrame + outOfOrder + oversized + c2 + close + trailingGarbage

        val res = reader.readFromSource(Buffer().write(allBytes)) as StateJournalReadResult.Read
        assertFalse(res.readErrorMidLaterRecord)
        assertFalse(res.journal.isTruncated)
        assertEquals(listOf(11L, 13L), res.journal.changes.map { it.seq })
        assertEquals("wan", res.journal.latestValues.single().value)

        val errorTypes = errorHandler.sdkErrorMessages.map { it.msg }
        assertEquals(3, errorTypes.count { it == SdkErrorType.StateJournalDecodeFail.toString() })
        assertEquals(2, errorTypes.count { it == SdkErrorType.StateJournalUnknownFrameFail.toString() })
        assertEquals(1, errorTypes.count { it == SdkErrorType.StateJournalOutOfOrderFail.toString() })
    }

    @Test
    fun `reader handles mid later record IO error and malformed frame and file size cap`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val openFrame = encodeRecord(
            StateJournalRecord(opening = StateJournalOpen(process_identifier = "proc", initial_seq = 0L)),
        )
        val c1 = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 1L, timestamp_ms = 100L, state_name = "network", new_value = "wifi")),
        )

        // Malformed wire type after c1 -> stops before c2, showsStopped=true, readErrorMidLaterRecord=true, tracks DecodeFail
        val malformed = byteArrayOf(0x0E)
        val c2AfterMalformed = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 2L, timestamp_ms = 101L, state_name = "network", new_value = "none")),
        )
        val malformedRes = StateJournalReader(errorHandler)
            .readFromSource(
                Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + malformed + c2AfterMalformed),
            ) as StateJournalReadResult.Read
        assertTrue(malformedRes.readErrorMidLaterRecord)
        assertTrue(malformedRes.journal.showsStopped)
        assertEquals(listOf(1L), malformedRes.journal.changes.map { it.seq })
        assertEquals(setOf("network"), malformedRes.journal.staleStates)
        assertEquals(SdkErrorType.StateJournalDecodeFail.toString(), errorHandler.sdkErrorMessages.single().msg)

        // Mid-later-record IOException -> stops, showsStopped=true, readErrorMidLaterRecord=true, NOT tracked
        val ioErrors = FakeErrorHandler(throwOnSdkError = true)
        val prefixBytes = STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + byteArrayOf(0x12, 0x05, 0x01)
        val failingSource = object : Source {
            private var offset = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (offset >= prefixBytes.size) {
                    throw IOException("disk failure")
                }
                val toWrite = minOf(byteCount.toInt(), prefixBytes.size - offset)
                sink.write(prefixBytes, offset, toWrite)
                offset += toWrite
                return toWrite.toLong()
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }.buffer()
        val ioRes = StateJournalReader(ioErrors).readFromSource(failingSource) as StateJournalReadResult.Read
        assertTrue(ioRes.readErrorMidLaterRecord)
        assertTrue(ioRes.journal.showsStopped)
        assertEquals(setOf("network"), ioRes.journal.staleStates)
        assertTrue(ioErrors.sdkErrorMessages.isEmpty())

        // File larger than maxFileBytes stops cleanly with nothing tracked
        val capErrors = FakeErrorHandler(throwOnSdkError = true)
        val c2 = encodeRecord(
            StateJournalRecord(change = StateJournalChange(seq = 2L, timestamp_ms = 101L, state_name = "network", new_value = "wan")),
        )
        val exactLimit = (STATE_JOURNAL_VERSION_HEADER.size + openFrame.size + c1.size).toLong()
        val capRes = StateJournalReader(capErrors, maxFileBytes = exactLimit)
            .readFromSource(Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + c2)) as StateJournalReadResult.Read
        assertFalse(capRes.readErrorMidLaterRecord)
        assertEquals(listOf(1L), capRes.journal.changes.map { it.seq })
        assertTrue(capErrors.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `writer stops on size limit oversized record write failure missing folder and shutdown or throwing worker`() {
        // 1. File size limit reserves room for stop record
        val (partDir1, target1) = setupPartDir()
        val err1 = FakeErrorHandler(throwOnSdkError = true)
        val tel1 = FakeInternalTelemetryService()
        val openData = JournalOpenData("proc", 0L, 100L, listOf(StateEntry("network", "wifi", false)), emptyMap())
        val changeData = JournalChangeData(1L, 101L, "network", "none", false, emptyMap())
        val openFrameSize = ProtoFrameReader.encodeLengthDelimitedFrame(
            STATE_JOURNAL_RECORD_TAG,
            StateJournalRecord.ADAPTER.encode(
                StateJournalRecord(
                    opening = StateJournalOpen(
                        process_identifier = "proc",
                        initial_seq = 0L,
                        part_start_time_ms = 100L,
                        initial_values = listOf(StateValueEntry("network", "wifi", false)),
                    ),
                ),
            ),
        ).size
        val tightFileLimit = STATE_JOURNAL_VERSION_HEADER.size + openFrameSize + STATE_JOURNAL_STOP_FRAME_BYTES + 2L
        val writer1 = StateJournalWriter(target1, directWorker(), err1, tel1, maxFileBytes = tightFileLimit)
        assertEquals(StateJournalRecordSettlement.WRITTEN, writer1.enqueueOpen(openData)?.settlement)
        val droppedByFileLimit = writer1.enqueueChange(changeData)
        assertEquals(StateJournalRecordSettlement.DROPPED, droppedByFileLimit?.settlement)
        assertTrue(writer1.isStopped)
        writer1.closeFile()

        val decoded1 = (StateJournalReader(err1).read(FileSessionPartSource(partDir1)) as StateJournalReadResult.Read).journal
        assertTrue(decoded1.showsStopped)
        assertTrue(decoded1.isTruncated)
        assertEquals(1, countLimit(tel1, StateV2Constants.LIMIT_JOURNAL_STOPPED))

        // 1b. Oversized change record stops writer with stop record; oversized opening writes nothing
        val (partDir1b, target1b) = setupPartDir()
        val err1b = FakeErrorHandler(throwOnSdkError = true)
        val tel1b = FakeInternalTelemetryService()
        val smallRecordLimit = openFrameSize.toLong() + 4L
        val oversizedChange = JournalChangeData(1L, 101L, "network", "v".repeat(200), false, emptyMap())
        val writer1b = StateJournalWriter(target1b, directWorker(), err1b, tel1b, maxRecordBytes = smallRecordLimit)
        assertEquals(StateJournalRecordSettlement.WRITTEN, writer1b.enqueueOpen(openData)?.settlement)
        assertEquals(StateJournalRecordSettlement.DROPPED, writer1b.enqueueChange(oversizedChange)?.settlement)
        assertTrue(writer1b.isStopped)
        writer1b.closeFile()
        val decoded1b = (StateJournalReader(err1b).read(FileSessionPartSource(partDir1b)) as StateJournalReadResult.Read).journal
        assertTrue(decoded1b.showsStopped)
        assertTrue(decoded1b.isTruncated)
        assertTrue(decoded1b.changes.isEmpty())
        assertEquals(1, countLimit(tel1b, StateV2Constants.LIMIT_JOURNAL_STOPPED))

        val (partDir1c, target1c) = setupPartDir()
        val err1c = FakeErrorHandler(throwOnSdkError = true)
        val tel1c = FakeInternalTelemetryService()
        val writer1c = StateJournalWriter(target1c, directWorker(), err1c, tel1c, maxRecordBytes = 4L)
        assertEquals(StateJournalRecordSettlement.DROPPED, writer1c.enqueueOpen(openData)?.settlement)
        assertTrue(writer1c.isStopped)
        writer1c.closeFile()
        assertFalse(File(partDir1c, STATE_JOURNAL_FILE_NAME).exists())
        assertTrue(StateJournalReader(err1c).read(FileSessionPartSource(partDir1c)) is StateJournalReadResult.Absent)
        assertEquals(1, countLimit(tel1c, StateV2Constants.LIMIT_JOURNAL_STOPPED))

        // 2. Partial write failure truncates back to last whole record and appends stop record
        val (partDir2, target2) = setupPartDir()
        val err2 = FakeErrorHandler(throwOnSdkError = false)
        val tel2 = FakeInternalTelemetryService()
        var failSecondWrite = true
        val writer2 = StateJournalWriter(
            target = target2,
            worker = directWorker(),
            errorHandler = err2,
            telemetryService = tel2,
            channelFactory = { file ->
                val real = RealJournalFileChannel(file, FileWriteCounters("b", "f"))
                object : JournalFileChannel by real {
                    private var writes = 0
                    override fun write(bytes: ByteArray) {
                        writes++
                        if (writes == 2 && failSecondWrite) {
                            failSecondWrite = false
                            real.write(bytes.copyOf(3))
                            throw IOException("simulated disk full")
                        }
                        real.write(bytes)
                    }
                }
            },
        )
        assertEquals(StateJournalRecordSettlement.WRITTEN, writer2.enqueueOpen(openData)?.settlement)
        assertEquals(StateJournalRecordSettlement.DROPPED, writer2.enqueueChange(changeData)?.settlement)
        writer2.closeFile()

        val read2 = StateJournalReader(FakeErrorHandler(throwOnSdkError = true)).read(FileSessionPartSource(partDir2))
        val decoded2 = (read2 as StateJournalReadResult.Read).journal
        assertTrue(decoded2.showsStopped)
        assertTrue(decoded2.changes.isEmpty())
        assertEquals(SdkErrorType.StateJournalWriteFail.toString(), err2.sdkErrorMessages.single().msg)
        assertEquals(1, countLimit(tel2, StateV2Constants.LIMIT_JOURNAL_STOPPED))

        // 3. Missing folder tracks NO write error from journal writer and counts stop once
        val (partDir3, target3) = setupPartDir()
        partDir3.deleteRecursively()
        val err3 = FakeErrorHandler(throwOnSdkError = true)
        val tel3 = FakeInternalTelemetryService()
        val writer3 = StateJournalWriter(target3, directWorker(), err3, tel3)
        assertEquals(StateJournalRecordSettlement.DROPPED, writer3.enqueueOpen(openData)?.settlement)
        assertTrue(writer3.isStopped)
        assertTrue(err3.sdkErrorMessages.isEmpty())
        assertEquals(1, countLimit(tel3, StateV2Constants.LIMIT_JOURNAL_STOPPED))

        // 4. Shut-down worker returning cancelled Future & throwing worker never throw out of enqueue
        val (_, target4) = setupPartDir()
        val cancelledExecutor = object : AbstractExecutorService(), ScheduledExecutorService {
            override fun shutdown() {}
            override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
            override fun isShutdown(): Boolean = true
            override fun isTerminated(): Boolean = true
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
            override fun execute(command: Runnable) {}
            override fun submit(task: Runnable): Future<*> = FutureTask(task, Unit).apply { cancel(false) }
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
                throw UnsupportedOperationException()
            override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
                throw UnsupportedOperationException()
            override fun scheduleAtFixedRate(
                command: Runnable,
                initialDelay: Long,
                period: Long,
                unit: TimeUnit,
            ): ScheduledFuture<*> = throw UnsupportedOperationException()
            override fun scheduleWithFixedDelay(
                command: Runnable,
                initialDelay: Long,
                delay: Long,
                unit: TimeUnit,
            ): ScheduledFuture<*> = throw UnsupportedOperationException()
        }
        val writer4 = StateJournalWriter(
            target4,
            BackgroundWorker(cancelledExecutor),
            FakeErrorHandler(),
            FakeInternalTelemetryService(),
        )
        assertNull(writer4.enqueueOpen(openData))
        assertTrue(writer4.isStopped)

        val throwingExecutor = object : ScheduledExecutorService by cancelledExecutor {
            override fun submit(task: Runnable): Future<*> = error("worker broken")
        }
        val writer5 = StateJournalWriter(
            target4,
            BackgroundWorker(throwingExecutor),
            FakeErrorHandler(),
            FakeInternalTelemetryService(),
        )
        assertNull(writer5.enqueueOpen(openData))
        assertTrue(writer5.isStopped)
    }

    @Test
    fun `close record is written before closeFile closes channel even when queued during active drain`() {
        val (partDir, target) = setupPartDir()
        val telemetry = FakeInternalTelemetryService()
        val errorHandler = FakeErrorHandler()

        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            val writeEntered = CountDownLatch(1)
            val allowWriteFinish = CountDownLatch(1)
            val writeCount = AtomicInteger(0)

            val writer = StateJournalWriter(
                target = target,
                worker = BackgroundWorker(executor),
                errorHandler = errorHandler,
                telemetryService = telemetry,
                channelFactory = { file ->
                    val delegate = RealJournalFileChannel(file, target.counters)
                    object : JournalFileChannel by delegate {
                        override fun write(bytes: ByteArray) {
                            val idx = writeCount.incrementAndGet()
                            delegate.write(bytes)
                            if (idx == 2) {
                                writeEntered.countDown()
                                allowWriteFinish.await(5, TimeUnit.SECONDS)
                            }
                        }
                    }
                },
            )

            writer.enqueueOpen(JournalOpenData("proc-race", 0L, 100L, emptyList(), emptyMap()))
            writer.enqueueChange(JournalChangeData(1L, 110L, "screen", "Home", false, emptyMap()))
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

            // While the worker is finishing the change write, enqueue close and submit closeFile()
            val closeHandle = checkNotNull(
                writer.enqueueClose(JournalCloseData(1L, 0, null, emptyList())),
            )
            val sealFuture = executor.submit { writer.closeFile() }
            allowWriteFinish.countDown()
            sealFuture.get(5, TimeUnit.SECONDS)

            assertEquals(StateJournalRecordSettlement.WRITTEN, closeHandle.settlement)
            assertFalse(writer.isStopped)
            assertEquals(0, countLimit(telemetry, StateV2Constants.LIMIT_JOURNAL_STOPPED))

            val read = StateJournalReader(errorHandler).read(FileSessionPartSource(partDir))
            val decoded = (read as StateJournalReadResult.Read).journal
            assertNotNull(decoded.close)
            assertFalse(decoded.showsStopped)
            assertEquals(1L, decoded.close?.lastSeq)
        } finally {
            executor.shutdownNow()
        }

        // Also verify closeFile() flushes a queued close record even if seal executes ahead of a queued drain task
        val (partDir2, target2) = setupPartDir()
        val queuedTasks = ArrayDeque<Runnable>()
        val manualExecutor = object : AbstractExecutorService(), ScheduledExecutorService {
            override fun shutdown() {}
            override fun shutdownNow(): List<Runnable> = emptyList()
            override fun isShutdown(): Boolean = false
            override fun isTerminated(): Boolean = false
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
            override fun execute(command: Runnable) {
                queuedTasks.addLast(command)
            }
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = error("unused")
            override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
                error("unused")
            override fun scheduleAtFixedRate(
                command: Runnable,
                initialDelay: Long,
                period: Long,
                unit: TimeUnit,
            ): ScheduledFuture<*> = error("unused")
            override fun scheduleWithFixedDelay(
                command: Runnable,
                initialDelay: Long,
                delay: Long,
                unit: TimeUnit,
            ): ScheduledFuture<*> = error("unused")
        }
        val telemetry2 = FakeInternalTelemetryService()
        val errorHandler2 = FakeErrorHandler()
        val writer2 = StateJournalWriter(
            target = target2,
            worker = BackgroundWorker(manualExecutor),
            errorHandler = errorHandler2,
            telemetryService = telemetry2,
        )
        writer2.enqueueOpen(JournalOpenData("proc-race-2", 0L, 200L, emptyList(), emptyMap()))
        while (queuedTasks.isNotEmpty()) {
            queuedTasks.removeFirst().run()
        }

        val closeHandle2 = checkNotNull(
            writer2.enqueueClose(JournalCloseData(0L, 0, null, emptyList())),
        )
        // Run closeFile() before the queued drain task runs, then let the queued drain task execute
        writer2.closeFile()
        while (queuedTasks.isNotEmpty()) {
            queuedTasks.removeFirst().run()
        }

        assertEquals(StateJournalRecordSettlement.WRITTEN, closeHandle2.settlement)
        assertFalse(writer2.isStopped)
        assertEquals(0, countLimit(telemetry2, StateV2Constants.LIMIT_JOURNAL_STOPPED))
        val read2 = StateJournalReader(errorHandler2).read(FileSessionPartSource(partDir2))
        val decoded2 = (read2 as StateJournalReadResult.Read).journal
        assertNotNull(decoded2.close)
        assertFalse(decoded2.showsStopped)
    }

    @Test
    fun `change log span builder produces deterministic sha256 ids and proper truncated status`() {
        val partId = "ABCDEF0123456789ABCDEF0123456789"
        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "emb-session",
            startTimeNanos = 1_000_000L,
            endTimeNanos = 2_000_000L,
            attributes = listOf(
                Attribute("emb.process_identifier", "proc-xyz"),
                Attribute("emb.session_part_id", partId),
                Attribute("emb.user_session_id", "USER123"),
            ),
        )
        val journal = DecodedStateJournal(
            open = JournalOpenData("proc-xyz", 0L, 1L, emptyList(), emptyMap()),
            changes = listOf(JournalChangeData(1L, 1L, "network", "wifi", false, emptyMap())),
            limits = emptyList(),
            close = null,
            showsStopped = false,
            highestSeq = 1L,
            latestValues = listOf(StateEntry("network", "wifi", false)),
            staleStates = emptySet(),
        )

        val first = checkNotNull(StateChangeLogSpanBuilder.build(journal, sessionSpan))
        val second = checkNotNull(StateChangeLogSpanBuilder.build(journal, sessionSpan))
        assertEquals(first, second)

        val expectedDigest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
        val expectedTrace = expectedDigest.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
        val expectedSpan = expectedDigest.copyOfRange(16, 24).joinToString("") { "%02x".format(it) }
        assertEquals(expectedTrace, first.traceId)
        assertEquals(expectedSpan, first.spanId)
        assertEquals("0000000000000000", first.parentSpanId)
        assertNull(first.links)
        assertEquals(Span.Status.ERROR, first.status)
        val attrs = first.attributes.orEmpty().associate { it.key to it.data }
        assertEquals(EmbType.State.value, attrs[EmbType.State.key])
        assertEquals(PrivateSpan.value, attrs[PrivateSpan.key])
        assertEquals("true", attrs[StateV2Constants.ATTR_TRUNCATED])
        assertEquals(ErrorCodeAttribute.Failure.value, attrs[ErrorCodeAttribute.Failure.key])

        // Missing partId, empty partId, or missing startTime returns null
        assertNull(StateChangeLogSpanBuilder.build(journal, sessionSpan.copy(startTimeNanos = null)))
        assertNull(StateChangeLogSpanBuilder.build(journal, sessionSpan.copy(attributes = emptyList())))
        assertNull(
            StateChangeLogSpanBuilder.build(
                journal,
                sessionSpan.copy(attributes = listOf(Attribute("emb.session_part_id", ""))),
            ),
        )
    }

    @Test
    fun `directory named state_journal pb and open IO failure read as absent while post-open read IO failure is unusable`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val reader = StateJournalReader(errorHandler)

        // 1. FileSessionPartSource returns null for a directory at STATE_JOURNAL_FILE_NAME -> Absent
        val partDir = tempFolder.newFolder("journal-is-dir")
        assertTrue(File(partDir, STATE_JOURNAL_FILE_NAME).mkdir())
        assertTrue(reader.read(FileSessionPartSource(partDir)) is StateJournalReadResult.Absent)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())

        // 2. IOException thrown from SessionPartSource.open() -> Absent
        val failingOpenSource = object : SessionPartSource {
            override fun exists(file: SessionPartFile): Boolean = true
            override fun open(file: SessionPartFile): okio.BufferedSource = throw IOException("open failed")
            override fun sizeBytes(file: SessionPartFile): Long = 100L
        }
        assertTrue(reader.read(failingOpenSource) is StateJournalReadResult.Absent)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())

        // 3. IOException thrown on first Source.read() after open() -> Unusable without decode error
        val failingFirstReadSource = object : SessionPartSource {
            override fun exists(file: SessionPartFile): Boolean = true
            override fun open(file: SessionPartFile): okio.BufferedSource = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("disk read error")
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() {}
            }.buffer()
            override fun sizeBytes(file: SessionPartFile): Long = 100L
        }
        assertTrue(reader.read(failingFirstReadSource) is StateJournalReadResult.Unusable)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `invalid protobuf frame bytes stop with decode error while valid huge stated length truncates cleanly`() {
        val openFrame = encodeRecord(StateJournalRecord(opening = StateJournalOpen("p", 0L, 1L)))
        val c1 = encodeRecord(
            StateJournalRecord(change = StateJournalChange(1L, 10L, "network", "wifi")),
        )

        // 1. Stated length >= 2^63 (varint with bit 63 set: 9x 0x80 + 0x01 = -2^63)
        val negativeLengthFrame = byteArrayOf(
            0x12,
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01,
        )
        // 2. Field number 0 (tag = 0x00) and field number 2^29 ((1L << 29) << 3 = 0x1_0000_0000L)
        val zeroFieldFrame = byteArrayOf(0x00, 0x01)
        val overMaxFieldFrame = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10, 0x00)
        // 3. Varint exceeding 10 bytes (10 continuation bytes) and 10th byte > 1 (0x02)
        val overTenByteVarintFrame = byteArrayOf(
            0x12,
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00,
        )
        val tenthByteAboveOneFrame = byteArrayOf(
            0x12,
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x02,
        )

        for (malformed in listOf(
            negativeLengthFrame,
            zeroFieldFrame,
            overMaxFieldFrame,
            overTenByteVarintFrame,
            tenthByteAboveOneFrame,
        )) {
            val errAfterOpen = FakeErrorHandler(throwOnSdkError = false)
            val afterOpen = StateJournalReader(errAfterOpen).readFromSource(
                Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + malformed),
            ) as StateJournalReadResult.Read
            assertTrue(afterOpen.journal.showsStopped)
            assertTrue(afterOpen.readErrorMidLaterRecord)
            assertEquals(1, afterOpen.journal.changes.size)
            assertEquals(SdkErrorType.StateJournalDecodeFail.toString(), errAfterOpen.sdkErrorMessages.single().msg)

            val errFirst = FakeErrorHandler(throwOnSdkError = false)
            val asFirst = StateJournalReader(errFirst).readFromSource(
                Buffer().write(STATE_JOURNAL_VERSION_HEADER + malformed),
            )
            assertTrue(asFirst is StateJournalReadResult.Unusable)
            assertEquals(SdkErrorType.StateJournalDecodeFail.toString(), errFirst.sdkErrorMessages.single().msg)
        }

        // 4. Valid positive stated length Long.MAX_VALUE (2^63 - 1 = 8x 0xFF + 0x7F) in short file -> torn tail
        val validHugeLengthFrame = byteArrayOf(
            0x12,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F,
            0x01, 0x02, 0x03,
        )
        val errHugeLater = FakeErrorHandler(throwOnSdkError = false)
        val hugeLater = StateJournalReader(errHugeLater).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + validHugeLengthFrame),
        ) as StateJournalReadResult.Read
        assertFalse(hugeLater.journal.showsStopped)
        assertFalse(hugeLater.readErrorMidLaterRecord)
        assertEquals(1, hugeLater.journal.changes.size)
        assertTrue(errHugeLater.sdkErrorMessages.isEmpty())

        val errHugeFirst = FakeErrorHandler(throwOnSdkError = false)
        val hugeFirst = StateJournalReader(errHugeFirst).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + validHugeLengthFrame),
        )
        assertTrue(hugeFirst is StateJournalReadResult.Absent)
        assertTrue(errHugeFirst.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `dropped close limit and stop records, close limit precedence, first limit wins, ordering and listed-only stale marks`() {
        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "emb-session",
            startTimeNanos = 1_000_000L,
            endTimeNanos = 2_000_000L,
            attributes = listOf(
                Attribute("emb.process_identifier", "proc-xyz"),
                Attribute("emb.session_part_id", "ABCDEF0123456789ABCDEF0123456789"),
                Attribute("emb.user_session_id", "USER123"),
            ),
        )
        val openFrame = encodeRecord(
            StateJournalRecord(
                opening = StateJournalOpen(
                    process_identifier = "proc-xyz",
                    initial_seq = 0L,
                    part_start_time_ms = 1L,
                    initial_values = listOf(
                        StateValueEntry("state-b", "b0", false),
                        StateValueEntry("state-a", "a0", false),
                    ),
                ),
            ),
        )
        val c1 = encodeRecord(StateJournalRecord(change = StateJournalChange(1L, 10L, "state-c", "c1")))
        val c2 = encodeRecord(StateJournalRecord(change = StateJournalChange(2L, 11L, "state-a", "a1")))
        val c3 = encodeRecord(StateJournalRecord(change = StateJournalChange(3L, 12L, "state-d", "d1")))
        val c4 = encodeRecord(StateJournalRecord(change = StateJournalChange(4L, 13L, "state-b", "b1")))
        val corruptRecord = byteArrayOf(0x12, 0x01, 0x0E)

        // 1. Opening order then first-change order; dropped corrupt close/limit/stop yields truncated & not stopped
        val err1 = FakeErrorHandler(throwOnSdkError = false)
        val r1 = StateJournalReader(err1).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + c2 + c3 + c4 + corruptRecord),
        ) as StateJournalReadResult.Read
        assertEquals(listOf("state-b", "state-a", "state-c", "state-d"), r1.journal.latestValues.map { it.name })
        assertNull(r1.journal.close)
        assertFalse(r1.journal.showsStopped)
        assertTrue(r1.journal.staleStates.isEmpty())
        val truncatedSpan = checkNotNull(StateChangeLogSpanBuilder.build(r1.journal, sessionSpan))
        assertEquals(Span.Status.ERROR, truncatedSpan.status)
        assertEquals("true", truncatedSpan.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_TRUNCATED }?.data)

        // 2. Journal WITH close states ONLY close's limits (ignores extra or conflicting limit records)
        val limStateA100 = encodeRecord(StateJournalRecord(limit = StateJournalLimit("state-a", 100, 5L, 20L)))
        val limStateB50 = encodeRecord(StateJournalRecord(limit = StateJournalLimit("state-b", 50, 6L, 21L)))
        val limGlobal = encodeRecord(StateJournalRecord(limit = StateJournalLimit("", 10_000, 7L, 22L)))
        val closeWithOwnLimit = encodeRecord(
            StateJournalRecord(
                close = StateJournalClose(
                    last_seq = 7L,
                    total_refused = 1,
                    has_global_limit = false,
                    state_summaries = listOf(
                        StateFinalEntry(
                            name = "state-a",
                            refused_count = 1,
                            has_state_limit = true,
                            state_limit = 200,
                            has_final_value = true,
                            final_value = "a-final",
                            final_seq = 7L,
                        ),
                    ),
                ),
            ),
        )
        val r2 = StateJournalReader(FakeErrorHandler()).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + limStateA100 + limStateB50 + limGlobal + closeWithOwnLimit),
        ) as StateJournalReadResult.Read
        val closedAttrs = checkNotNull(StateChangeLogSpanBuilder.build(r2.journal, sessionSpan))
            .attributes.orEmpty().associate { it.key to it.data }
        assertEquals("200", closedAttrs["${StateV2Constants.PREFIX_CHANGE_LIMIT}state-a"])
        assertNull(closedAttrs["${StateV2Constants.PREFIX_CHANGE_LIMIT}state-b"])
        assertNull(closedAttrs[StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT])

        // 3. Truncated journal with duplicate limit records keeps FIRST record's value for each limit
        val limStateA250 = encodeRecord(StateJournalRecord(limit = StateJournalLimit("state-a", 250, 8L, 23L)))
        val limGlobal20k = encodeRecord(StateJournalRecord(limit = StateJournalLimit("", 20_000, 9L, 24L)))
        val r3 = StateJournalReader(FakeErrorHandler()).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + openFrame + c1 + limStateA100 + limStateA250 + limGlobal + limGlobal20k),
        ) as StateJournalReadResult.Read
        val truncDupAttrs = checkNotNull(StateChangeLogSpanBuilder.build(r3.journal, sessionSpan))
            .attributes.orEmpty().associate { it.key to it.data }
        assertEquals("100", truncDupAttrs["${StateV2Constants.PREFIX_CHANGE_LIMIT}state-a"])
        assertEquals("10000", truncDupAttrs[StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT])

        // 4. staleStates includes only keys present in latestByName
        val emptyOpen = encodeRecord(StateJournalRecord(opening = StateJournalOpen("proc-xyz", 0L, 1L)))
        val zeroLimitOnly = encodeRecord(StateJournalRecord(limit = StateJournalLimit("zero-limit", 0, 1L, 10L)))
        val rOnlyLimit = StateJournalReader(FakeErrorHandler()).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + emptyOpen + zeroLimitOnly + STATE_JOURNAL_STOP_FRAME),
        ) as StateJournalReadResult.Read
        assertTrue(rOnlyLimit.journal.latestValues.isEmpty())
        assertTrue(rOnlyLimit.journal.staleStates.isEmpty())
        assertNull(rOnlyLimit.journal.toDeadProcessStateStamp())

        val listedNet = encodeRecord(StateJournalRecord(change = StateJournalChange(2L, 11L, "network", "wifi")))
        val rListedAndZeroLimit = StateJournalReader(FakeErrorHandler()).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + emptyOpen + zeroLimitOnly + listedNet),
        ) as StateJournalReadResult.Read
        assertEquals(listOf("network"), rListedAndZeroLimit.journal.latestValues.map { it.name })
        assertTrue(rListedAndZeroLimit.journal.staleStates.isEmpty())
        val stamp = checkNotNull(rListedAndZeroLimit.journal.toDeadProcessStateStamp())
        assertFalse(stamp.staleStates.contains("zero-limit"))

        val rStoppedWithZeroLimit = StateJournalReader(FakeErrorHandler()).readFromSource(
            Buffer().write(STATE_JOURNAL_VERSION_HEADER + emptyOpen + zeroLimitOnly + listedNet + STATE_JOURNAL_STOP_FRAME),
        ) as StateJournalReadResult.Read
        assertEquals(setOf("network"), rStoppedWithZeroLimit.journal.staleStates)
    }

    @Test
    fun `decoded record fields outside write-side constraints are kept as stored`() {
        val (partDir, _) = setupPartDir()
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        val err = FakeErrorHandler(throwOnSdkError = false)
        val openFrame = encodeRecord(StateJournalRecord(opening = StateJournalOpen("proc-1", 0L, 1L)))
        val weirdChange = encodeRecord(StateJournalRecord(change = StateJournalChange(1L, 10L, "BAD_NAME!", "val")))
        val negStateLimit = encodeRecord(StateJournalRecord(limit = StateJournalLimit("BAD_NAME!", -5, 2L, 11L)))
        val negGlobalLimit = encodeRecord(StateJournalRecord(limit = StateJournalLimit("", -1, 3L, 12L)))
        file.writeBytes(STATE_JOURNAL_VERSION_HEADER + openFrame + weirdChange + negStateLimit + negGlobalLimit)

        val read = StateJournalReader(err).read(FileSessionPartSource(partDir)) as StateJournalReadResult.Read
        assertTrue(err.sdkErrorMessages.isEmpty())
        assertEquals("BAD_NAME!", read.journal.changes.single().stateName)
        assertEquals(listOf(-5, -1), read.journal.limits.map { it.limitValue })

        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "emb-session",
            startTimeNanos = 1_000_000L,
            endTimeNanos = 2_000_000L,
            attributes = listOf(
                Attribute("emb.session_part_id", "ABCDEF0123456789ABCDEF0123456789"),
                Attribute("emb.process_identifier", ""),
            ),
        )
        val built = checkNotNull(StateChangeLogSpanBuilder.build(read.journal, sessionSpan))
        assertEquals("emb-state-BAD_NAME!", built.events.orEmpty().single().name)
        val builtAttrs = built.attributes.orEmpty().associate { it.key to it.data }
        assertEquals("-5", builtAttrs["${StateV2Constants.PREFIX_CHANGE_LIMIT}BAD_NAME!"])
        assertEquals("-1", builtAttrs[StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT])
        assertNull(builtAttrs["emb.process_identifier"])
    }

    private fun countLimit(telemetry: FakeInternalTelemetryService, name: String): Int =
        telemetry.appliedLimits.count { it == (name to AppliedLimitType.DROP) }

    private fun encodeRecord(record: StateJournalRecord): ByteArray =
        ProtoFrameReader.encodeLengthDelimitedFrame(
            STATE_JOURNAL_RECORD_TAG,
            StateJournalRecord.ADAPTER.encode(record),
        )
}
