package io.embrace.android.embracesdk.internal.logging

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

internal class RedTeamErrorHandlerReentrantFlushTest {

    @Test
    fun `reentrant flush inside sink record keeps inSink active and prevents recursive recording`() {
        val clock = FakeClock()
        val handler = ErrorHandlerImpl(clock::now, { _, _, _ -> })
        val recordCalls = AtomicInteger(0)
        val recordedTypes = mutableListOf<SdkErrorType>()

        val sink = object : SdkErrorSink {
            override fun record(snapshot: SdkErrorSnapshot) {
                recordedTypes.add(snapshot.type)
                if (recordCalls.incrementAndGet() == 1) {
                    handler.flush()
                    // Tracked on the same thread while still inside sink.record():
                    // must be deferred as a single ErrorSinkFail, not re-entered synchronously.
                    handler.trackSdkError(SdkErrorType.DeliverySchedulingFail, IllegalStateException("inner"))
                    assertEquals(1, recordCalls.get())
                }
            }
        }

        handler.drain(sink)
        handler.trackSdkError(SdkErrorType.PayloadStorageFail, IllegalArgumentException("outer"))

        assertEquals(listOf(SdkErrorType.PayloadStorageFail, SdkErrorType.ErrorSinkFail), recordedTypes)
    }
}
