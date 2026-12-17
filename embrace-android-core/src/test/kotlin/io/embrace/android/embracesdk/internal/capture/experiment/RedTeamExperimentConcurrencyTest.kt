@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.capture.experiment

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class RedTeamExperimentConcurrencyTest {

    @Test
    fun `concurrent track calls do not overwrite emb experiments with a stale snapshot`() {
        val delegate = FakeTelemetryDestination()
        val firstPublishEntered = CountDownLatch(1)
        val allowFirstPublishToFinish = CountDownLatch(1)
        val writeCount = AtomicInteger(0)

        val destination = object : TelemetryDestination by delegate {
            override fun addSessionPartAttribute(key: String, value: Any) {
                if (key == EmbCommonAttributes.EMB_EXPERIMENTS && writeCount.incrementAndGet() == 1) {
                    firstPublishEntered.countDown()
                    assertTrue(allowFirstPublishToFinish.await(5, TimeUnit.SECONDS))
                }
                delegate.addSessionPartAttribute(key, value)
            }
        }

        val service = ExperimentTrackingServiceImpl(
            configService = FakeConfigService(),
            telemetryService = FakeInternalTelemetryService(),
            telemetryDestination = destination,
        )

        val firstThread = thread {
            service.track(listOf(TrackedData.experiment(id = "exp1", variant = "a", startTimeMs = 100L)))
        }
        assertTrue(firstPublishEntered.await(5, TimeUnit.SECONDS))

        // Second thread tracks exp2 and finishes writing the complete value while firstThread is paused.
        service.track(listOf(TrackedData.experiment(id = "exp2", variant = "b", startTimeMs = 200L)))
        allowFirstPublishToFinish.countDown()
        firstThread.join(5_000L)

        assertEquals(
            "e:exp1:a:100;e:exp2:b:200",
            delegate.attributes[EmbCommonAttributes.EMB_EXPERIMENTS],
        )
    }
}
