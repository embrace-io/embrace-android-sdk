package io.embrace.android.embracesdk.internal.logging

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class RedTeamErrorHandlerSinkReplaceTest {

    // FINDING: drain(sink2) waits on sink2's in-flight records before closing sink1, causing spurious timeout/warning
    @Test
    fun `finding - replacing sink1 with sink2 must not wait on sink2 records before closing sink1`() {
        val warnings = mutableListOf<String>()
        val handler = ErrorHandlerImpl(
            now = FakeClock()::now,
            logcat = { _, msg, _ -> synchronized(warnings) { warnings.add(msg) } },
            closeTimeoutMs = 150,
        )
        val sink1Closed = AtomicBoolean(false)
        val sink1 = object : SdkErrorSink {
            override fun record(snapshot: SdkErrorSnapshot) {}
            override fun close() {
                sink1Closed.set(true)
            }
        }
        val sink2Entered = CountDownLatch(1)
        val releaseSink2 = CountDownLatch(1)
        val sink2 = SdkErrorSink {
            sink2Entered.countDown()
            releaseSink2.await(2, TimeUnit.SECONDS)
        }

        // First drain to sink1 (no records in flight on sink1)
        handler.drain(sink1)

        // Start a thread that keeps sink2 busy as soon as drain(sink2) swaps it in
        val sink1Started = CountDownLatch(1)
        val releaseSink1 = CountDownLatch(1)
        val slowSink1 = object : SdkErrorSink {
            override fun record(snapshot: SdkErrorSnapshot) {
                sink1Started.countDown()
                releaseSink1.await(2, TimeUnit.SECONDS)
            }

            override fun close() {
                sink1Closed.set(true)
            }
        }
        handler.drain(slowSink1)

        val t1 = Thread { handler.trackSdkError(SdkErrorType.DeliverySchedulingFail, IllegalStateException("on sink1")) }
        t1.start()
        assertTrue(sink1Started.await(2, TimeUnit.SECONDS))

        val drainThread = Thread { handler.drain(sink2) }
        drainThread.start()
        // Wait briefly until sink2 is installed and record on sink2 blocks
        val t2 = Thread {
            while (!sink2Entered.await(1, TimeUnit.MILLISECONDS)) {
                handler.trackSdkError(SdkErrorType.IntakeFail, IllegalArgumentException("on sink2-${System.nanoTime()}"))
            }
        }
        t2.start()
        assertTrue(sink2Entered.await(2, TimeUnit.SECONDS))

        // Now finish sink1's only in-flight record while sink2 remains blocked
        releaseSink1.countDown()
        t1.join(2000)

        // sink1 should close promptly without timing out on sink2
        drainThread.join(2000)
        releaseSink2.countDown()
        t2.join(2000)

        assertTrue(sink1Closed.get())
        assertTrue(
            "Should not log spurious timeout warning for sink1 when only sink2 had records in flight: $warnings",
            warnings.none { it.contains("Replaced SDK error sink") },
        )
    }
}
