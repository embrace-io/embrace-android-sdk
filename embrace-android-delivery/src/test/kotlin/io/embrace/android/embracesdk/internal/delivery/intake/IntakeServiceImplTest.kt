package io.embrace.android.embracesdk.internal.delivery.intake

import io.embrace.android.embracesdk.concurrency.BlockableExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.FakeSchedulingService
import io.embrace.android.embracesdk.fakes.FakeSpanRollupRule
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType.Attachment
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType.Log
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageServiceImpl
import io.embrace.android.embracesdk.internal.delivery.storage.SerializationAction
import io.embrace.android.embracesdk.internal.delivery.storage.StorageOutcome
import io.embrace.android.embracesdk.internal.delivery.storedTelemetryRunnableComparator
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.PriorityRunnable
import io.embrace.android.embracesdk.internal.worker.PriorityThreadPoolExecutor
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class IntakeServiceImplTest {

    companion object {
        private const val UUID = "uuid"
        private const val PROCESS_ID = "pid"
    }

    private lateinit var intakeService: IntakeService
    private lateinit var payloadStorageService: FakePayloadStorageService
    private lateinit var cacheStorageService: FakePayloadStorageService
    private lateinit var schedulingService: FakeSchedulingService
    private lateinit var executorService: BlockableExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var rollupRule: FakeSpanRollupRule
    private lateinit var spanRollup: SpanRollup

    private val serializer = TestPlatformSerializer()
    private val sessionEnvelope = Envelope(
        data = SessionPartPayload(spans = listOf(Span(name = "session-span"))),
    )
    private val replacementSessionEnvelope = Envelope(
        data = SessionPartPayload(spans = listOf(Span(name = "replacement-session-span"))),
    )
    private val logEnvelope = Envelope(
        data = LogPayload(logs = listOf(Log(body = "Log data"))),
    )
    private val attachmentEnvelope = Envelope(
        data = Pair("my-id", ByteArray(2)),
    )
    private val sessionDataExpected = run {
        val baos = ByteArrayOutputStream()
        serializer.toJson(sessionEnvelope, Envelope.sessionEnvelopeSerializer, GZIPOutputStream(baos))
        baos.toByteArray()
    }
    private val logDataExpected = run {
        val baos = ByteArrayOutputStream()
        serializer.toJson(logEnvelope, Envelope.logEnvelopeSerializer, GZIPOutputStream(baos))
        baos.toByteArray()
    }

    private val clock = FakeClock()
    private val sessionMetadata = StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Session)
    private val attachmentMetadata =
        StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, Attachment, payloadType = PayloadType.Attachment)
    private val logMetadata = StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, Log, payloadType = PayloadType.Log)
    private val networkMetadata = StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Blob)
    private val crashMetadata = StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Crash)
    private val sessionMetadata2 = StoredTelemetryMetadata(
        clock.apply { tick(100L) }.now(),
        UUID,
        PROCESS_ID,
        SupportedEnvelopeType.Session,
    )
    private val logMetadata2 = StoredTelemetryMetadata(clock.apply { tick(100L) }.now(), UUID, PROCESS_ID, Log)
    private val attachmentMetadata2 =
        StoredTelemetryMetadata(clock.apply { tick(100L) }.now(), UUID, PROCESS_ID, Attachment)
    private val networkMetadata2 =
        StoredTelemetryMetadata(clock.apply { tick(100L) }.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Blob)
    private val crashMetadata2 =
        StoredTelemetryMetadata(clock.apply { tick(100L) }.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Crash)

    @Before
    fun setUp() {
        payloadStorageService = FakePayloadStorageService()
        cacheStorageService = FakePayloadStorageService()
        schedulingService = FakeSchedulingService()
        executorService = BlockableExecutorService(blockingMode = true)
        errorHandler = FakeErrorHandler(false)
        rollupRule = FakeSpanRollupRule("rollup-span") { spans -> spans.map { it.copy(name = "rolled-up-span") } }
        spanRollup = SpanRollup(listOf(rollupRule), errorHandler)
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(executorService),
            spanRollup,
        )
    }

    @Test
    fun `graceful shutdown on crash`() {
        with(intakeService) {
            take(sessionEnvelope, sessionMetadata)
            take(logEnvelope, logMetadata)
            shutdown()
            try {
                take(sessionEnvelope, sessionMetadata)
            } catch (_: RejectedExecutionException) {
                // this is an artifact of testing - WorkerThreadPool typically passes in an
                // executor that has a custom rejection handler
            }
        }

        assertEquals(2, payloadStorageService.storedPayloads().size)
        val sessionObj = payloadStorageService.storedPayloads()[0]
        val logObj = payloadStorageService.storedPayloads()[1]
        assertArrayEquals(sessionDataExpected, sessionObj)
        assertArrayEquals(logDataExpected, logObj)

        // assert scheduling service was notified
        assertEquals(2, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `take log`() {
        intakeService.take(logEnvelope, logMetadata)
        executorService.runCurrentlyBlocked()

        // assert filename is valid & contains correct metadata
        val filename = payloadStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(Log, metadata.envelopeType)

        // assert payload was stored
        val obj = payloadStorageService.storedPayloads().single()
        assertArrayEquals(logDataExpected, obj)

        // assert scheduling service was notified
        assertEquals(1, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `take attachment`() {
        intakeService.take(attachmentEnvelope, attachmentMetadata)
        executorService.runCurrentlyBlocked()

        // assert filename is valid & contains correct metadata
        val filename = payloadStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(Attachment, metadata.envelopeType)

        // assert payload was stored
        val obj = payloadStorageService.storedPayloads().single()
        assertNotNull(obj)

        // assert scheduling service was notified
        assertEquals(1, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `take session`() {
        intakeService.take(sessionEnvelope, sessionMetadata)
        executorService.runCurrentlyBlocked()

        // assert filename is valid & contains correct metadata
        val filename = payloadStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(SupportedEnvelopeType.Session, metadata.envelopeType)

        // assert payload was stored
        val obj = payloadStorageService.storedPayloads().single()
        assertArrayEquals(sessionDataExpected, obj)

        // assert scheduling service was notified
        assertEquals(1, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `cache session`() {
        intakeService.take(sessionEnvelope, sessionMetadata.copy(complete = false))
        executorService.runCurrentlyBlocked()

        // assert filename is valid & contains correct metadata
        val filename = cacheStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(SupportedEnvelopeType.Session, metadata.envelopeType)

        // assert payload was stored
        val obj = cacheStorageService.storedPayloads().single()
        assertArrayEquals(sessionDataExpected, obj)

        // assert scheduling service was NOT notified
        assertEquals(0, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `multiple cache attempts are ignored`() {
        val cache1 = StoredTelemetryMetadata(clock.now(), UUID, "1", SupportedEnvelopeType.Session, complete = false)
        val cache2 = StoredTelemetryMetadata(clock.now(), UUID, "2", SupportedEnvelopeType.Session, complete = false)
        val cache3 = StoredTelemetryMetadata(clock.now(), UUID, "3", SupportedEnvelopeType.Session, complete = false)
        intakeService.take(sessionEnvelope, cache1)
        intakeService.take(sessionEnvelope, cache2)
        intakeService.take(sessionEnvelope, cache3)
        executorService.runCurrentlyBlocked()

        // only one file was stored and it's the most recent one
        val filename = cacheStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(SupportedEnvelopeType.Session, metadata.envelopeType)
        assertEquals("3", metadata.processIdentifier)
    }

    @Test
    fun `I O exception in payload storage is not tracked`() {
        payloadStorageService.failStorage = true
        val future = intakeService.take(logEnvelope, logMetadata)
        executorService.runCurrentlyBlocked()

        // assert nothing was stored but no exception was thrown
        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(IntakeResult.NotAttempted, future.get())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `non I O exception in payload storage is tracked`() {
        val failure = IllegalStateException("bug")
        val service = IntakeServiceImpl(
            schedulingService,
            object : PayloadStorageService by payloadStorageService {
                override fun store(metadata: StoredTelemetryMetadata, action: SerializationAction): StorageOutcome =
                    throw failure
            },
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(executorService),
            spanRollup,
        )
        val future = service.take(logEnvelope, logMetadata)
        executorService.runCurrentlyBlocked()

        assertEquals(IntakeResult.NotAttempted, future.get())
        assertSame(failure, errorHandler.sdkErrorMessages.single().throwable)
    }

    @Test
    fun `interrupted I O exception is not tracked but restores the interrupt status`() {
        executorService.blockingMode = false
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            onStored = { throw InterruptedIOException() },
        )

        assertEquals(IntakeResult.Stored, future.get())
        assertTrue(Thread.interrupted())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `I O exception in onStored is not tracked`() {
        executorService.blockingMode = false
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            onStored = { throw IOException("disk full") },
        )

        assertEquals(IntakeResult.Stored, future.get())
        assertEquals(1, schedulingService.payloadIntakeCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `priority ordering`() {
        // construct priority executor & wait with latch until all tasks submitted
        val executor = PriorityThreadPoolExecutor(
            Executors.defaultThreadFactory(),
            { _, _ -> },
            1,
            1,
            storedTelemetryRunnableComparator,
        )
        val latch = CountDownLatch(1)
        executor.submit(
            PriorityRunnable(sessionMetadata) {
                latch.await(1000, TimeUnit.MILLISECONDS)
            },
        )
        val worker = PriorityWorker<StoredTelemetryMetadata>(executor)
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            TestPlatformSerializer(),
            worker,
            spanRollup,
        )
        with(intakeService) {
            take(sessionEnvelope, sessionMetadata)
            take(logEnvelope, crashMetadata)
            take(logEnvelope, networkMetadata)
            take(attachmentEnvelope, attachmentMetadata)
            take(logEnvelope, logMetadata)
            clock.tick(1000)
            take(attachmentEnvelope, attachmentMetadata2)
            take(logEnvelope, logMetadata2)
            take(logEnvelope, networkMetadata2)
            take(logEnvelope, crashMetadata2)
            take(sessionEnvelope, sessionMetadata2)

            // stop blocking the executor
            latch.countDown()
        }
        worker.shutdownAndWait(1000)
        assertEquals(10, payloadStorageService.storedPayloadCount())
        assertEquals(10, payloadStorageService.storeCount.get())

        // assert payloads were prioritized in the expected order
        val observedTypes = payloadStorageService.storedFilenames().map {
            val metadata = StoredTelemetryMetadata.fromFilename(it).getOrThrow()
            metadata.envelopeType
        }
        val expected = listOf(
            SupportedEnvelopeType.Crash,
            SupportedEnvelopeType.Crash,
            SupportedEnvelopeType.Session,
            SupportedEnvelopeType.Session,
            Attachment,
            Attachment,
            Log,
            Log,
            SupportedEnvelopeType.Blob,
            SupportedEnvelopeType.Blob,
        )
        assertEquals(expected, observedTypes)
    }

    @Test
    fun `cancelled cache future is removed from the executor queue`() {
        val executor = PriorityThreadPoolExecutor(
            Executors.defaultThreadFactory(),
            { _, _ -> },
            1,
            1,
            storedTelemetryRunnableComparator,
        )
        val latch = CountDownLatch(1)
        executor.submit(
            PriorityRunnable(sessionMetadata) {
                latch.await(1000, TimeUnit.MILLISECONDS)
            },
        )
        val worker = PriorityWorker<StoredTelemetryMetadata>(executor)
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            TestPlatformSerializer(),
            worker,
            spanRollup,
        )

        val f1 = intakeService.take(sessionEnvelope, sessionMetadata.copy(complete = false))
        val f2 = intakeService.take(sessionEnvelope, sessionMetadata.copy(complete = false))

        assertTrue(f1.isCancelled)
        assertFalse(executor.queue.contains(f1 as Runnable))
        assertTrue(executor.queue.contains(f2 as Runnable))

        latch.countDown()
        worker.shutdownAndWait(1000)
        assertEquals(1, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `previous cached session snapshot is cleaned up automatically by IntakeServiceImpl`() {
        executorService.blockingMode = false
        val snapshot1 = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            intakeService.take(intake = sessionEnvelope, metadata = this)
        }

        // Log payload intake doesn't affect session cache
        intakeService.take(
            intake = logEnvelope,
            metadata = StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = UUID,
                processIdentifier = PROCESS_ID,
                envelopeType = Log,
                complete = true,
            ),
        )
        assertTrue(cacheStorageService.storedFilenames().contains(snapshot1.filename))

        // New snapshot replaces old one
        val snapshot2 = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            intakeService.take(intake = sessionEnvelope, metadata = this)
        }
        assertFalse(cacheStorageService.storedFilenames().contains(snapshot1.filename))
        assertTrue(cacheStorageService.storedFilenames().contains(snapshot2.filename))

        // Complete session payload cleans up snapshot
        val session = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
        ).apply {
            intakeService.take(intake = sessionEnvelope, metadata = this)
        }
        assertFalse(cacheStorageService.storedFilenames().contains(snapshot2.filename))
        assertTrue(payloadStorageService.storedFilenames().contains(session.filename))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a new empty crash envelope replaces the old copy and a native crash keeps it`() {
        executorService.blockingMode = false
        val snapshot1 = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.Unknown,
        ).apply {
            intakeService.take(intake = logEnvelope, metadata = this)
        }

        assertEquals(snapshot1.filename, cacheStorageService.storedFilenames().single())

        val snapshot2 = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.Unknown,
        ).apply {
            intakeService.take(intake = logEnvelope, metadata = this)
        }

        assertEquals(snapshot2.filename, cacheStorageService.storedFilenames().single())

        // A native crash is always an earlier process's, so this process may still need its own empty envelope.
        intakeService.take(
            intake = logEnvelope,
            metadata = StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = UUID,
                processIdentifier = PROCESS_ID,
                envelopeType = SupportedEnvelopeType.Crash,
                complete = true,
                payloadType = PayloadType.NativeCrash,
            ),
        )

        assertEquals(snapshot2.filename, cacheStorageService.storedFilenames().single())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `explicit staleEntry takes precedence over internal cache tracking`() {
        executorService.blockingMode = false

        // Cache a session snapshot — tracked internally by IntakeServiceImpl
        val snapshot = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            intakeService.take(intake = sessionEnvelope, metadata = this)
        }
        assertEquals(1, cacheStorageService.storedPayloadCount())

        // Resurrection provides an explicit staleEntry for a different metadata.
        // The explicit staleEntry should be deleted, NOT the internally tracked snapshot.
        val resurrectionSource = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "other-uuid",
            processIdentifier = "old-pid",
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            cacheStorageService.store(this) {
                it.write("old".toByteArray())
            }
        }
        assertEquals(2, cacheStorageService.storedPayloadCount())

        intakeService.take(
            intake = sessionEnvelope,
            metadata = StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = UUID,
                processIdentifier = PROCESS_ID,
                envelopeType = SupportedEnvelopeType.Session,
                complete = true,
            ),
            staleEntry = resurrectionSource,
        )

        // resurrectionSource was deleted (explicit staleEntry), snapshot is still present
        assertFalse(cacheStorageService.storedFilenames().contains(resurrectionSource.filename))
        assertTrue(cacheStorageService.storedFilenames().contains(snapshot.filename))
        assertEquals(1, payloadStorageService.storedPayloadCount())
    }

    @Test
    fun `complete intake with no prior cached or not cacheable payloads deletes nothing`() {
        executorService.blockingMode = false

        intakeService.take(intake = sessionEnvelope, metadata = sessionMetadata)
        intakeService.take(intake = logEnvelope, metadata = logMetadata)

        assertEquals(2, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.deleteCount.get())
    }

    @Test
    fun `intake of cache request for unexpected envelope type will succeed but produce SDK error`() {
        executorService.blockingMode = false
        val cache1 =
            StoredTelemetryMetadata(clock.now(), UUID, PROCESS_ID, SupportedEnvelopeType.Blob, false, PayloadType.Aei).apply {
                intakeService.take(
                    intake = logEnvelope,
                    metadata = this,
                )
            }

        assertEquals(cache1.filename, cacheStorageService.storedFilenames().single())
        assertEquals(SdkErrorType.IntakeUnexpectedType.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `take returns a future that resolves after storage`() {
        val future = intakeService.take(sessionEnvelope, sessionMetadata)
        assertFalse(future.isDone)
        assertEquals(0, payloadStorageService.storedPayloadCount())
        executorService.runCurrentlyBlocked()
        assertTrue(future.isDone)
        assertEquals(IntakeResult.Stored, future.get())
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(1, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `JVM crash intake shuts scheduling down and persists sync`() {
        val jvmCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )

        intakeService.take(logEnvelope, jvmCrashMetadata)
        assertEquals(1, schedulingService.shutdownCount)
        assertEquals(0, schedulingService.payloadIntakeCount)

        // crash was persisted to delivery storage, ready for next launch
        val filename = payloadStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(SupportedEnvelopeType.Crash, metadata.envelopeType)
        assertEquals(PayloadType.JvmCrash, metadata.payloadType)
    }

    @Test
    fun `JVM crash intake does not trigger for incomplete envelope`() {
        val incompleteCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.JvmCrash,
        )

        intakeService.take(logEnvelope, incompleteCrashMetadata)

        assertEquals(0, schedulingService.shutdownCount)
        assertEquals(1, executorService.tasksBlockedCount())
        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `native crash intake is not handled synchronously`() {
        val nativeCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.NativeCrash,
        )

        intakeService.take(logEnvelope, nativeCrashMetadata)

        assertEquals(0, schedulingService.shutdownCount)
        assertEquals(1, executorService.tasksBlockedCount())
        assertEquals(0, payloadStorageService.storedPayloadCount())

        executorService.runCurrentlyBlocked()
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(1, schedulingService.payloadIntakeCount)
    }

    @Test
    fun `React Native crash intake persists sync`() {
        val rnCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.ReactNativeCrash,
        )

        intakeService.take(logEnvelope, rnCrashMetadata)
        assertEquals(1, schedulingService.shutdownCount)
        assertEquals(0, schedulingService.payloadIntakeCount)

        val filename = payloadStorageService.storedFilenames().single()
        val metadata = StoredTelemetryMetadata.fromFilename(filename).getOrThrow()
        assertEquals(SupportedEnvelopeType.Crash, metadata.envelopeType)
        assertEquals(PayloadType.ReactNativeCrash, metadata.payloadType)
    }

    @Test
    fun `JVM crash intake deletes the staleEntry synchronously`() {
        val stale = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "stale-uuid",
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.Unknown,
        ).apply {
            cacheStorageService.store(this) { it.write("stale".toByteArray()) }
        }
        assertEquals(1, cacheStorageService.storedPayloadCount())

        val jvmCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = UUID,
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )

        intakeService.take(logEnvelope, jvmCrashMetadata, staleEntry = stale)

        assertEquals(1, schedulingService.shutdownCount)
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertFalse(cacheStorageService.storedFilenames().contains(stale.filename))
    }

    @Test
    fun `crash teardown routes subsequent session intake through synchronous path`() {
        // create snapshot from periodic caching
        val snapshotMetadata = sessionMetadata.copy(
            timestamp = clock.tick(),
            uuid = "snapshot-uuid",
            complete = false,
        )
        intakeService.take(sessionEnvelope, snapshotMetadata)
        executorService.runCurrentlyBlocked()
        assertEquals(1, cacheStorageService.storedPayloadCount())

        // submit JVM crash payload
        val jvmCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "crash-uuid",
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )
        intakeService.take(logEnvelope, jvmCrashMetadata)

        // submit final session payload after crash
        val crashSessionMetadata = sessionMetadata.copy(timestamp = clock.tick(), uuid = "crash-session")
        intakeService.take(sessionEnvelope, crashSessionMetadata)

        // both crash payload and crash session are persisted synchronously, snapshot file is deleted
        assertEquals(2, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())

        // a snapshot that raced the crash is rejected, so no copy of the crashed part outlives it in the cache
        assertIntakeRejected(
            sessionEnvelope,
            sessionMetadata.copy(
                timestamp = clock.tick(),
                uuid = "late-snapshot",
                complete = false,
            ),
        )

        // subsequent crash rejected
        assertIntakeRejected(
            logEnvelope,
            StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = "crash-uuid",
                processIdentifier = PROCESS_ID,
                envelopeType = SupportedEnvelopeType.Crash,
                complete = true,
                payloadType = PayloadType.JvmCrash,
            ),
        )
    }

    @Test
    fun `a snapshot still queued when a crash is taken is cancelled rather than stored after the crashing part`() {
        val executor = PriorityThreadPoolExecutor(
            Executors.defaultThreadFactory(),
            { _, _ -> },
            1,
            1,
            storedTelemetryRunnableComparator,
        )
        val latch = CountDownLatch(1)
        executor.submit(
            PriorityRunnable(sessionMetadata) {
                latch.await(1000, TimeUnit.MILLISECONDS)
            },
        )
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            TestPlatformSerializer(),
            PriorityWorker(executor),
            spanRollup,
        )
        val queuedSnapshot = intakeService.take(sessionEnvelope, sessionMetadata.copy(uuid = "queued-snapshot", complete = false))

        intakeService.take(
            logEnvelope,
            StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = "crash-uuid",
                processIdentifier = PROCESS_ID,
                envelopeType = SupportedEnvelopeType.Crash,
                complete = true,
                payloadType = PayloadType.JvmCrash,
            ),
        )
        intakeService.take(sessionEnvelope, sessionMetadata.copy(timestamp = clock.tick(), uuid = "crash-session"))
        assertTrue(queuedSnapshot.isCancelled)
        assertFalse(executor.queue.contains(queuedSnapshot as Runnable))

        // the worker runs whatever is still queued once it's released, then teardown ends
        latch.countDown()
        intakeService.shutdown()
        assertEquals(2, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `shutting down at the end of crash teardown seals intake`() {
        intakeService.take(
            logEnvelope,
            StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = "crash-uuid",
                processIdentifier = PROCESS_ID,
                envelopeType = SupportedEnvelopeType.Crash,
                complete = true,
                payloadType = PayloadType.JvmCrash,
            ),
        )
        intakeService.shutdown()

        assertIntakeRejected(
            logEnvelope,
            StoredTelemetryMetadata(
                timestamp = clock.tick(),
                uuid = "log-after-teardown",
                processIdentifier = PROCESS_ID,
                envelopeType = Log,
                complete = true,
                payloadType = PayloadType.Log,
            ),
        )
    }

    @Test
    fun `all complete payloads arriving during crash teardown before sealing are persisted, not dropped`() {
        val jvmCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "crash-uuid",
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )
        intakeService.take(logEnvelope, jvmCrashMetadata)
        assertEquals(1, payloadStorageService.storedPayloadCount())

        val logInWindow = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "log-in-window",
            processIdentifier = PROCESS_ID,
            envelopeType = Log,
            complete = true,
            payloadType = PayloadType.Log,
        )
        val attachmentInWindow = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "attachment-in-window",
            processIdentifier = PROCESS_ID,
            envelopeType = Attachment,
            complete = true,
            payloadType = PayloadType.Attachment,
        )
        // a session part resurrected from an earlier process
        val resurrectedSessionMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "resurrected-session",
            processIdentifier = "old-pid",
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
        )
        intakeService.take(logEnvelope, logInWindow)
        intakeService.take(attachmentEnvelope, attachmentInWindow)
        intakeService.take(sessionEnvelope, resurrectedSessionMetadata)
        assertEquals(4, payloadStorageService.storedPayloadCount())

        // the crashing process's own session part, and a log taken after it
        val crashSessionMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "crash-session",
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Session,
            complete = true,
        )
        val logAfterCrashingPart = logInWindow.copy(timestamp = clock.tick(), uuid = "log-after-crashing-part")
        intakeService.take(sessionEnvelope, crashSessionMetadata)
        intakeService.take(logEnvelope, logAfterCrashingPart)
        assertEquals(6, payloadStorageService.storedPayloadCount())
        assertEquals(0, executorService.tasksBlockedCount())
    }

    @Test
    fun `duplicate cache takes will result in the first future being canceled`() {
        val f1 = intakeService.take(sessionEnvelope, sessionMetadata.copy(complete = false))
        assertFalse(f1.isDone)
        assertFalse(f1.isCancelled)
        val f2 = intakeService.take(sessionEnvelope, sessionMetadata.copy(complete = false))
        assertTrue(f1.isCancelled)
        assertTrue(f1.isDone)
        executorService.runCurrentlyBlocked()
        assertEquals(1, cacheStorageService.storedPayloadCount())
        assertFalse(f2.isCancelled)
        assertTrue(f2.isDone)
    }

    @Test
    fun `onStored is invoked once the payload has been written to disk`() {
        var storedCount = 0
        intakeService.take(sessionEnvelope, sessionMetadata, onStored = { storedCount++ })

        // the store is queued on the worker, so nothing is on disk yet
        assertEquals(0, storedCount)

        executorService.runCurrentlyBlocked()
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(1, storedCount)
    }

    @Test
    fun `a throwing onStored does not skip scheduling or stale entry cleanup`() {
        executorService.blockingMode = false
        val stale = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "stale-uuid",
            processIdentifier = "old-pid",
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            cacheStorageService.store(this) { it.write("stale".toByteArray()) }
        }
        val failure = IllegalStateException("onStored failed")
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            staleEntry = stale,
            onStored = { throw failure },
        )

        assertEquals(IntakeResult.Stored, future.get())
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertFalse(cacheStorageService.storedFilenames().contains(stale.filename))
        assertEquals(1, schedulingService.payloadIntakeCount)
        assertSame(failure, errorHandler.sdkErrorMessages.single().throwable)
    }

    @Test
    fun `onStored is not invoked when the payload fails to store`() {
        payloadStorageService.failStorage = true
        var storedCount = 0
        intakeService.take(sessionEnvelope, sessionMetadata, onStored = { storedCount++ })
        executorService.runCurrentlyBlocked()

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, storedCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `onStored is not invoked when storage service rejects a storage call`() {
        payloadStorageService.rejectStorage = true
        var storedCount = 0
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            onStored = { storedCount++ },
        )
        executorService.runCurrentlyBlocked()

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, storedCount)
        assertEquals(IntakeResult.RetryableFailure, future.get())
        assertEquals(0, schedulingService.payloadIntakeCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `onStored is not invoked when the storage call fails`() {
        var storedCount = 0
        payloadStorageService.reportFailure = true
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            onStored = { storedCount++ },
        )
        executorService.runCurrentlyBlocked()
        assertEquals(0, storedCount)
        assertEquals(IntakeResult.PermanentFailure, future.get())
        assertEquals(0, schedulingService.payloadIntakeCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a failed or rejected payload storage call does not delete the stale entry it was meant to replace`() {
        executorService.blockingMode = false
        val stale = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = "stale-uuid",
            processIdentifier = "old-pid",
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        ).apply {
            cacheStorageService.store(this) { it.write("stale".toByteArray()) }
        }
        payloadStorageService.rejectStorage = true

        intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            staleEntry = stale,
        )

        assertTrue(cacheStorageService.storedFilenames().contains(stale.filename))
        assertEquals(0, payloadStorageService.storedPayloadCount())
    }

    @Test
    fun `onStored is not invoked when the storage layer prunes the new payload`() {
        val outputDir = Files.createTempDirectory("intake").toFile().apply { deleteRecursively() }
        val fileStorageService = PayloadStorageServiceImpl(
            outputDir = lazy { outputDir },
            worker = PriorityWorker(BlockableExecutorService(blockingMode = false)),
            processIdProvider = { PROCESS_ID },
            errorHandler = errorHandler,
            clock = clock,
            storageLimit = 1,
        )
        intakeService = IntakeServiceImpl(
            schedulingService,
            fileStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(executorService),
            spanRollup,
        )
        var storedCount = 0
        intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata,
            onStored = { storedCount++ },
        )
        executorService.runCurrentlyBlocked()
        assertEquals(1, storedCount)

        val future = intakeService.take(
            intake = logEnvelope,
            metadata = networkMetadata2,
            onStored = { storedCount++ },
        )
        executorService.runCurrentlyBlocked()

        assertEquals(IntakeResult.RetryableFailure, future.get())
        assertEquals(1, storedCount)
        assertEquals(listOf(sessionMetadata), fileStorageService.getPayloadsByPriority())
        assertEquals(1, schedulingService.payloadIntakeCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `onStored is not invoked when the payload is dropped after sealing`() {
        // a crash in the current process seals the intake service once its teardown shuts intake down
        val jvmCrashMetadata = StoredTelemetryMetadata(
            timestamp = clock.tick(),
            uuid = "crash-uuid",
            processIdentifier = PROCESS_ID,
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )
        intakeService.take(logEnvelope, jvmCrashMetadata)
        intakeService.shutdown()
        assertEquals(1, payloadStorageService.storedPayloadCount())

        var storedCount = 0
        val future = intakeService.take(
            intake = sessionEnvelope,
            metadata = sessionMetadata2,
            onStored = { storedCount++ },
        )

        // the payload was dropped, so the caller is not told to discard its own copy
        assertEquals(IntakeResult.NotAttempted, future.get())
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(0, storedCount)
    }

    @Test
    fun `taking a payload whose filename already exists overwrites the stored file`() {
        val outputDir = Files.createTempDirectory("intake").toFile().apply { deleteRecursively() }
        val fileStorageService = PayloadStorageServiceImpl(
            outputDir = lazy { outputDir },
            worker = PriorityWorker(BlockableExecutorService(blockingMode = false)),
            processIdProvider = { PROCESS_ID },
            errorHandler = errorHandler,
            clock = clock,
        )
        intakeService = IntakeServiceImpl(
            schedulingService,
            fileStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(executorService),
            spanRollup,
        )

        var storedCount = 0
        intakeService.take(sessionEnvelope, sessionMetadata, onStored = { storedCount++ })
        intakeService.take(replacementSessionEnvelope, sessionMetadata, onStored = { storedCount++ })
        executorService.runCurrentlyBlocked()

        val file = outputDir.listFiles()?.single() ?: error("File not found")
        assertEquals(sessionMetadata.filename, file.name)
        val observed = serializer.fromJson(GZIPInputStream(file.inputStream()), Envelope.sessionEnvelopeSerializer)
        assertEquals("replacement-session-span", observed.data.spans?.single()?.name)

        assertEquals(2, storedCount)
        assertEquals(listOf(sessionMetadata), fileStorageService.getPayloadsByPriority())
        assertEquals(2, schedulingService.payloadIntakeCount)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `complete, cached and crash-time session payloads are rolled up before they are stored`() {
        val envelope = Envelope(
            resource = EnvelopeResource(appVersion = "1.0"),
            metadata = EnvelopeMetadata(userId = "user"),
            version = "0.1.0",
            type = "spans",
            data = SessionPartPayload(
                spans = listOf(Span(name = "rollup-span"), Span(name = "other-span")),
                spanSnapshots = listOf(Span(name = "rollup-span")),
            ),
        )
        val expected = envelope.copy(
            data = SessionPartPayload(
                spans = listOf(Span(name = "rolled-up-span"), Span(name = "other-span")),
                spanSnapshots = listOf(Span(name = "rolled-up-span")),
            ),
        )

        intakeService.take(envelope, sessionMetadata.copy(complete = false))
        executorService.runCurrentlyBlocked()
        assertEquals(listOf(expected), cacheStorageService.storedSessions())

        intakeService.take(envelope, sessionMetadata)
        executorService.runCurrentlyBlocked()
        assertEquals(listOf(expected), payloadStorageService.storedSessions())
        assertEquals("complete payload should reuse the cached payload's result", 1, rollupRule.received.size)

        intakeService.take(logEnvelope, crashMetadata.copy(payloadType = PayloadType.JvmCrash))
        intakeService.take(envelope, sessionMetadata2)
        assertEquals(listOf(expected, expected), payloadStorageService.storedSessions())
        assertEquals("complete payload should clear the result", 2, rollupRule.received.size)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `payloads that are not sessions are never rolled up`() {
        intakeService.take(logEnvelope, logMetadata)
        intakeService.take(logEnvelope, crashMetadata)
        intakeService.take(attachmentEnvelope, attachmentMetadata)
        executorService.runCurrentlyBlocked()
        assertEquals(3, payloadStorageService.storedPayloadCount())
        assertEquals(0, rollupRule.received.size)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `original session payload is stored when the rollup fails`() {
        spanRollup = SpanRollup(listOf(FakeSpanRollupRule("session-span") { error("failed") }), errorHandler)
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(executorService),
            spanRollup,
        )
        val future = intakeService.take(sessionEnvelope, sessionMetadata)
        executorService.runCurrentlyBlocked()

        assertEquals(IntakeResult.Stored, future.get())
        assertEquals(listOf(sessionEnvelope), payloadStorageService.storedSessions())
        assertEquals(SdkErrorType.SpanRollupFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    private fun FakePayloadStorageService.storedSessions(): List<Envelope<SessionPartPayload>> =
        storedPayloadMetadata().filter { it.envelopeType == SupportedEnvelopeType.Session }.map {
            serializer.fromJson(GZIPInputStream(checkNotNull(loadPayloadAsStream(it))), Envelope.sessionEnvelopeSerializer)
        }

    private fun assertIntakeRejected(envelope: Envelope<*>, metadata: StoredTelemetryMetadata) {
        val service = when {
            metadata.complete -> payloadStorageService
            else -> cacheStorageService
        }
        service.clearStorage()
        try {
            intakeService.take(envelope, metadata)
        } catch (_: RejectedExecutionException) {
            // expected: worker is shut down (the production rejection handler would log and drop)
        }
        assertEquals(0, service.storedPayloadCount())
    }
}
