// Target path: embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/RedTeamPublicApiAndDslTest.kt
// Run command: ./gradlew :embrace-android-sdk:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.RedTeamPublicApiAndDslTest"
@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.api.delegate.ChildSpanDataCollector
import io.embrace.android.embracesdk.internal.api.delegate.LogsApiDelegate
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.instance.BufferingSdkInstance
import io.embrace.android.embracesdk.internal.instance.SdkApiDispatcher
import io.embrace.android.embracesdk.internal.instance.recordingSdkApi
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.internal.network.EmbraceNetworkRequestDsl
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class RedTeamPublicApiAndDslTest {

    // Finding 3 / C8 case 3.L3: Embrace.logException(throwingThrowable) crashes the host app (regression from 9.5.0)
    @Test
    fun `C8_3_L3 logException does not crash when throwable message getter throws`() {
        val calls = mutableListOf<String>()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val dispatcher = SdkApiDispatcher(
            initialTarget = recordingSdkApi(calls),
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = ExternalOtelConfig(),
            onStart = { _, _ -> },
            onDisable = {},
        )
        val badThrowable = object : RuntimeException() {
            override val message: String get() = error("message getter boom")
        }

        // Must NOT throw out of the public SDK API (9.5.0 caught this inside SdkApiDispatcher.logException)
        dispatcher.logException(badThrowable)
    }

    // Finding 3 / C8 case 3.L3: LogsApiDelegate.logMessage with throwing Throwable.message drops the entire log
    @Test
    fun `C8_3_L3 logMessage with exception whose message getter throws still records the log with type name`() {
        val logService = FakeLogService()
        val telemetryService = FakeInternalTelemetryService()
        val initServices = TestInitServices(fakeTelemetryService = telemetryService, otelSdkMode = OtelSdkMode.COMPAT)
        val delegate = LogsApiDelegate(
            logService = lazy { logService },
            attachmentService = AttachmentService(),
            errorHandler = initServices.errorHandler,
            payloadStore = null,
            serializer = initServices.jsonSerializer,
            telemetryService = telemetryService,
        )
        val badThrowable = object : RuntimeException() {
            override val message: String get() = error("message getter boom")
        }

        delegate.logMessage("fallback", Severity.Error) { setException(badThrowable) }
        assertEquals(1, logService.loggedMessages.size)
        assertEquals("fallback", logService.loggedMessages.single().message)
    }

    // Finding 9 & 13 / C8 case 3.S12: BufferingSdkInstance validation & SpanDslRecorder limits
    @Test
    fun `C8_3_S12 BufferingSdkInstance recordCompletedSpan rejects inverted times and SpanDslRecorder allows replacing existing key at limit`() {
        val clock = FakeClock(1000L)
        val buffer = BufferingSdkInstance(clock, FakeErrorHandler(throwOnSdkError = false))

        assertFalse(
            "Inverted start/end timestamps should not be accepted as recorded",
            buffer.recordCompletedSpan("bad-times", startTimeMs = 200L, endTimeMs = 100L),
        )

        var replaceResult = false
        var reservedResult = true
        var invalidLinkResult = true
        buffer.recordCompletedSpan("full", startTimeMs = 100L, endTimeMs = 200L) {
            repeat(100) { i -> assertTrue(setAttribute("k$i", "v$i")) }
            replaceResult = setAttribute("k0", "updated")
            reservedResult = setAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoof")
            invalidLinkResult = addLink(NoopEmbraceSdkSpan)
        }
        assertTrue("Replacing an existing key at the attribute limit should succeed", replaceResult)
        assertFalse("Reserved emb.experiments key should be rejected", reservedResult)
        assertFalse("Invalid/Noop span link should be rejected", invalidLinkResult)
    }

    // Finding 10 / C8 case 3.N3: calling completed() twice leaks bytesSent/bytesReceived from first call
    @Test
    fun `C8_3_N3 network DSL completed called twice clears bytesSent and bytesReceived from earlier call`() {
        val dsl = EmbraceNetworkRequestDsl("https://example.com/a", HttpMethod.Get, 100L, 200L)
        dsl.completed(200) {
            bytesSent = 500L
            bytesReceived = 1000L
        }
        dsl.completed(500)
        val built = checkNotNull(dsl.build())
        assertEquals(500, built.responseCode)
        assertNull("bytesSent from superseded completed() call leaked", built.bytesSent)
        assertNull("bytesReceived from superseded completed() call leaked", built.bytesReceived)
    }

    // Finding 14 / C8 cases 3.N4, 3.N5, 3.N6: documented network DSL invariants not enforced
    @Test
    fun `C8_3_N4_to_N6 network DSL rejects statusCode outside 100 to 599 non-http URL and endTime not after startTime`() {
        val badStatus = EmbraceNetworkRequestDsl("https://example.com/a", HttpMethod.Get, 100L, 200L).apply {
            completed(99)
        }.build()
        assertNull("statusCode 99 is outside documented 100..599 range", badStatus)

        val badScheme = EmbraceNetworkRequestDsl("ftp://example.com/a", HttpMethod.Get, 100L, 200L).apply {
            completed(200)
        }.build()
        assertNull("Non-http(s) URL violates documented KDoc constraint", badScheme)

        val equalTimes = EmbraceNetworkRequestDsl("https://example.com/a", HttpMethod.Get, 200L, 200L).apply {
            completed(200)
        }.build()
        assertNull("endTimeMs == startTimeMs violates documented endTimeMs > startTimeMs", equalTimes)
    }

    // Finding 12 / C8 cases 3.S16, 3.S17, 3.S18: ChildSpanDataCollector timestamp normalization, limits, links, exception
    @Test
    fun `C8_3_S16_to_S18 ChildSpanDataCollector normalizes nanosecond event timestamps rejects links and records exception`() {
        val clock = FakeClock(1_700_000_000_000L)
        val collector = ChildSpanDataCollector(clock, "exception")

        assertFalse(collector.addLink(invalidEmbraceSpanContext))

        val millis = 1_700_000_000_123L
        val nanos = millis.millisToNanos()
        assertTrue(collector.addEvent("ns-event", timestampMs = nanos))
        assertEquals(
            "Nanosecond timestamp should be normalized to millis before converting to nanos",
            nanos,
            collector.events.single().timestampNanos,
        )

        assertTrue(collector.recordException(IllegalStateException("boom")))
        assertEquals("exception", collector.events.last().name)
        assertNotNull(collector.events.last().attributes["exception.type"])
    }

    // C9 case 4.10: concurrent reads and swaps of EmbraceInternalApi.delegate
    @Test
    fun `C9_4_10 concurrent swaps of EmbraceInternalApi delegate and calls on held internalInterface do not throw`() {
        val previous = EmbraceInternalApi.delegate
        val held = EmbraceInternalApi.internalInterface
        val pool = Executors.newFixedThreadPool(2)
        val latch = CountDownLatch(2)
        val failures = mutableListOf<Throwable>()
        try {
            pool.execute {
                try {
                    repeat(500) { i ->
                        EmbraceInternalApi.delegate =
                            if (i % 2 == 0) NoopEmbraceInternalInterface else NoopEmbraceInternalInterface
                    }
                } catch (t: Throwable) {
                    synchronized(failures) { failures.add(t) }
                } finally {
                    latch.countDown()
                }
            }
            pool.execute {
                try {
                    repeat(500) {
                        held.isNetworkSpanForwardingEnabled()
                        held.addEnvelopeResource("k", "v")
                        held.setHostedSdkVersion("1.0")
                    }
                } catch (t: Throwable) {
                    synchronized(failures) { failures.add(t) }
                } finally {
                    latch.countDown()
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertTrue("Unexpected concurrency errors: $failures", failures.isEmpty())
        } finally {
            EmbraceInternalApi.delegate = previous
            pool.shutdown()
        }
    }
}
