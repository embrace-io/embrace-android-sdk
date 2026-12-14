package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.fakeEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeEnvelopeResource
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore.Companion.createNativeCrashEnvelopeMetadata
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

internal class RedTeamCachedLogEnvelopeStoreCapTest {

    // C14 Case 11: cached log envelope at exactly its cap succeeds; one byte under fails
    @Test
    fun `cached log envelope at exact cap loads and one byte over fails`() {
        val dir = Files.createTempDirectory("cached-env-cap").toFile()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val serializer = TestPlatformSerializer()
        val executor = BlockingScheduledExecutorService()
        val meta = createNativeCrashEnvelopeMetadata("session-1", "proc-1")

        val writer = CachedLogEnvelopeStoreImpl(
            outputDir = lazy { dir },
            worker = PriorityWorker(executor),
            errorHandler = errorHandler,
            serializer = serializer,
            clock = FakeClock(),
        )
        writer.create(meta, fakeEnvelopeResource, fakeEnvelopeMetadata)
        val writtenSize = File(dir, meta.filename).length()

        val exactCapStore = CachedLogEnvelopeStoreImpl(
            outputDir = lazy { dir },
            worker = PriorityWorker(executor),
            errorHandler = errorHandler,
            serializer = serializer,
            clock = FakeClock(),
            maxEnvelopeBytes = writtenSize,
        )
        assertNotNull(exactCapStore.get(meta))

        val underCapStore = CachedLogEnvelopeStoreImpl(
            outputDir = lazy { dir },
            worker = PriorityWorker(executor),
            errorHandler = errorHandler,
            serializer = serializer,
            clock = FakeClock(),
            maxEnvelopeBytes = writtenSize - 1,
        )
        assertNull(underCapStore.get(meta))
    }
}
