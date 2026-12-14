package io.embrace.android.embracesdk.internal.delivery.storage

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.nio.file.Files

internal class RedTeamFileStorageInterruptTest {

    // FINDING (regression from #5039): FileStorageServiceImpl.store swallows InterruptedIOException without restoring interrupt flag
    @Test
    fun `finding - InterruptedIOException during store must restore thread interrupt status`() {
        val dir = Files.createTempDirectory("fs-interrupt").toFile()
        val service = FileStorageServiceImpl(
            outputDir = lazy { dir },
            worker = PriorityWorker(BlockingScheduledExecutorService()),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            clock = FakeClock(),
        )
        val meta = StoredTelemetryMetadata(
            timestamp = 1000L,
            uuid = "uuid-1",
            processIdentifier = "proc-1",
            envelopeType = SupportedEnvelopeType.Session,
            payloadType = PayloadType.Session,
            complete = true,
            userSessionId = "us-1",
            sessionPartId = "sp-1",
        )

        try {
            val outcome = service.store(meta) { throw InterruptedIOException("interrupted") }
            assertEquals(StorageOutcome.Failed, outcome)
            assertTrue(
                "Thread interrupt flag must be restored after InterruptedIOException",
                Thread.currentThread().isInterrupted,
            )
        } finally {
            Thread.interrupted()
        }
    }
}
