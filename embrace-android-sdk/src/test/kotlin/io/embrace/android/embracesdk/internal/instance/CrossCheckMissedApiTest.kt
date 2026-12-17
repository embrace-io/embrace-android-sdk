@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogService
import io.embrace.android.embracesdk.internal.api.delegate.LogsApiDelegate
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.logs.LogDsl
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class CrossCheckMissedApiTest {

    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var logService: FakeLogService
    private lateinit var logsDelegate: LogsApiDelegate
    private var networkActionsFinished = 0
    private lateinit var sdk: SdkApiDispatcher

    @Before
    fun setUp() {
        clock = FakeClock(1000L)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        logService = FakeLogService()
        logsDelegate = LogsApiDelegate(
            logService = lazyOf(logService),
            attachmentService = AttachmentService(),
            errorHandler = errorHandler,
            payloadStore = null,
            serializer = EmbraceSerializer(),
            telemetryService = FakeInternalTelemetryService(),
        )
        val noop = NoopSdkInstance(clock, errorHandler, "")
        val target = object : SdkInstance by noop {
            override fun logMessage(
                message: String,
                severity: Severity,
                attributes: Map<String, Any>,
                action: (LogDsl.() -> Unit)?,
            ) = logsDelegate.logMessage(message, severity, attributes, action)

            override fun recordNetworkRequest(
                url: String,
                httpMethod: HttpMethod,
                startTimeMs: Long,
                endTimeMs: Long,
                action: NetworkRequestDsl.() -> Unit,
            ) {
                val dsl = io.embrace.android.embracesdk.internal.network.EmbraceNetworkRequestDsl(
                    url,
                    httpMethod,
                    startTimeMs,
                    endTimeMs,
                )
                dsl.apply(action)
                if (dsl.build() != null) {
                    networkActionsFinished++
                }
            }
        }
        sdk = SdkApiDispatcher(
            target,
            FakeInternalTelemetryService(),
            errorHandler,
            ExternalOtelConfig(),
            onStart = { _, _ -> },
            onDisable = {},
        )
    }

    @Test
    fun `logMessage keeps the log when its DSL action throws`() {
        sdk.logMessage("hello", Severity.Error) {
            setException(IllegalStateException("boom"))
            error("caller action threw")
        }
        assertEquals("log was dropped when action threw", 1, logService.loggedMessages.size)
    }

    @Test
    fun `recordNetworkRequest keeps the request when its DSL action throws after completed`() {
        sdk.recordNetworkRequest("https://example.com", HttpMethod.Get, 100L, 200L) {
            completed(200)
            error("caller action threw")
        }
        assertEquals("network request was dropped when action threw", 1, networkActionsFinished)
    }

    @Test
    fun `logMessage keeps the log when exception getMessage throws`() {
        val hostile = object : RuntimeException() {
            override val message: String
                get() = error("hostile getMessage")
        }
        sdk.logMessage("hello", Severity.Error) {
            setException(hostile)
        }
        assertEquals("log was dropped when getMessage threw", 1, logService.loggedMessages.size)
    }

    @Test
    fun `logCustomStacktrace with null message omits exception message attribute`() {
        sdk.logCustomStacktrace(arrayOf(StackTraceElement("A", "b", "A.kt", 1)), Severity.Error)
        val logged = logService.loggedMessages.single()
        assertFalse(
            "exception.message was set to '${logged.attributes[ExceptionAttributes.EXCEPTION_MESSAGE]}'",
            logged.attributes.containsKey(ExceptionAttributes.EXCEPTION_MESSAGE),
        )
    }

    @Test
    fun `pre-start SpanDslRecorder allows replacing an existing attribute at maxCustomAttributeCount`() {
        val buffer = BufferingSdkInstance(clock, errorHandler)
        val max = OtelLimitsConfigImpl.getMaxCustomAttributeCount()
        var replaced = false
        buffer.recordCompletedSpan("s", 1, 2) {
            repeat(max) { i -> assertTrue(setAttribute("k$i", "old-$i")) }
            replaced = setAttribute("k0", "new-0")
        }
        assertTrue("pre-start setAttribute rejected replacing existing key at cap", replaced)
    }
}
