package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.fakeEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeEnvelopeResource
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore.Companion.createNativeCrashEnvelopeMetadata
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CachedLogEnvelopeStoreImplTest {

    private lateinit var outputDir: File
    private lateinit var store: CachedLogEnvelopeStoreImpl
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var serializer: PlatformSerializer
    private lateinit var executor: BlockingScheduledExecutorService

    @Before
    fun setUp() {
        outputDir = Files.createTempDirectory("temp").toFile().apply {
            mkdirs()
        }
        errorHandler = FakeErrorHandler()
        serializer = TestPlatformSerializer()
        executor = BlockingScheduledExecutorService()

        store = CachedLogEnvelopeStoreImpl(
            outputDir = lazy { outputDir },
            worker = PriorityWorker(executor),
            errorHandler = errorHandler,
            serializer = serializer,
            clock = FakeClock(),
        )
    }

    @Test
    fun `payload can be written, retrieved, and deleted`() {
        store.create(
            storedTelemetryMetadata = fakeNativeCrashEnvelope,
            resource = fakeEnvelopeResource,
            metadata = fakeEnvelopeMetadata,
        )

        val anotherCrashMetadata = createNativeCrashEnvelopeMetadata(
            sessionPartId = "another-session",
            processIdentifier = "another-process",
        )

        assertNull(store.get(anotherCrashMetadata))
        val envelope = checkNotNull(store.get(fakeNativeCrashEnvelope))
        with(envelope) {
            assertEquals(fakeEnvelopeResource, resource)
            assertEquals(fakeEnvelopeMetadata, metadata)
        }

        store.clear()
        executor.queueCompletionTask()
        assertNull(store.get(fakeNativeCrashEnvelope))
    }

    @Test
    fun `an envelope larger than the maximum size is not loaded`() {
        errorHandler.throwOnSdkError = false
        val cappedStore = CachedLogEnvelopeStoreImpl(
            outputDir = lazy { outputDir },
            worker = PriorityWorker(executor),
            errorHandler = errorHandler,
            serializer = serializer,
            clock = FakeClock(),
            maxEnvelopeBytes = 10,
        )
        cappedStore.create(
            storedTelemetryMetadata = fakeNativeCrashEnvelope,
            resource = fakeEnvelopeResource,
            metadata = fakeEnvelopeMetadata,
        )
        assertNull(cappedStore.get(fakeNativeCrashEnvelope))
        assertEquals(SdkErrorType.PayloadStorageFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `an envelope at exactly the maximum size loads and one byte over does not`() {
        errorHandler.throwOnSdkError = false
        store.create(
            storedTelemetryMetadata = fakeNativeCrashEnvelope,
            resource = fakeEnvelopeResource,
            metadata = fakeEnvelopeMetadata,
        )
        val size = File(outputDir, fakeNativeCrashEnvelope.filename).length()

        assertNotNull(cappedStore(size).get(fakeNativeCrashEnvelope))
        assertNull(cappedStore(size - 1).get(fakeNativeCrashEnvelope))
        assertEquals(SdkErrorType.PayloadStorageFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    private fun cappedStore(maxEnvelopeBytes: Long) = CachedLogEnvelopeStoreImpl(
        outputDir = lazy { outputDir },
        worker = PriorityWorker(executor),
        errorHandler = errorHandler,
        serializer = serializer,
        clock = FakeClock(),
        maxEnvelopeBytes = maxEnvelopeBytes,
    )

    companion object {
        val fakeNativeCrashEnvelope = createNativeCrashEnvelopeMetadata(
            sessionPartId = "old-session-id",
            processIdentifier = "old-process-id",
        )
    }
}
