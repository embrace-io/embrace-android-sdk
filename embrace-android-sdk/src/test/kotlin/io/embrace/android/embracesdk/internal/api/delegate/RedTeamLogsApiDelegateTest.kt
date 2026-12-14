@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Red-team tests for the log DSL (C8, cases 3.L3, 3.L4, 3.L5 and 3.L10).
 * Belongs at embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/api/delegate/.
 * Setup is copied from LogsApiDelegateTest.
 */
internal class RedTeamLogsApiDelegateTest {

    private lateinit var delegate: LogsApiDelegate
    private lateinit var logService: FakeLogService

    @Before
    fun setUp() {
        logService = FakeLogService()
        val telemetryService = FakeInternalTelemetryService()
        val initServices = TestInitServices(fakeTelemetryService = telemetryService, otelSdkMode = OtelSdkMode.COMPAT)
        delegate = LogsApiDelegate(
            logService = lazy { logService },
            attachmentService = AttachmentService(),
            errorHandler = initServices.errorHandler,
            payloadStore = null,
            serializer = initServices.jsonSerializer,
            telemetryService = telemetryService,
        )
    }

    // 3.L10: at 9.5.0 logCustomStacktrace(stacktrace) with no message sent no exception.message attribute.
    @Test
    fun `C8 3_L10 deprecated logCustomStacktrace without a message adds no exception message`() {
        delegate.logCustomStacktrace(RuntimeException("test").stackTrace)
        val log = logService.loggedMessages.single()
        assertEquals("", log.message)
        assertEquals("handled", log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertNull("exception.message is now an empty string", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
    }

    // 3.L3: a throwable with a null message and a cause still gives a type, an empty message and a stacktrace.
    @Test
    fun `C8 3_L3 exception with null message and a cause`() {
        delegate.logMessage("msg", Severity.Error) { setException(IllegalStateException(null, RuntimeException("cause"))) }
        val log = logService.loggedMessages.single()
        assertEquals("IllegalStateException", log.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    // 3.L3: a throwable whose getMessage() throws must not lose the log.
    @Test
    fun `C8 3_L3 exception whose message getter throws still records the log`() {
        val broken = object : RuntimeException() {
            override val message: String get() = error("broken getMessage")
        }
        runCatching { delegate.logMessage("msg", Severity.Error) { setException(broken) } }
        assertEquals("the log is lost when the throwable's getter throws", 1, logService.loggedMessages.size)
    }

    // 3.L4: an empty custom stacktrace still records the log as a handled exception.
    @Test
    fun `C8 3_L4 empty custom stacktrace`() {
        delegate.logMessage("msg", Severity.Error) { setCustomStacktrace(emptyArray()) }
        val log = logService.loggedMessages.single()
        assertEquals("handled", log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    // 3.L5: an empty message with an exception set is still recorded.
    @Test
    fun `C8 3_L5 empty message with an exception`() {
        delegate.logMessage("", Severity.Error) { setException(IllegalStateException("boom")) }
        val log = logService.loggedMessages.single()
        assertEquals("", log.message)
        assertEquals("boom", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
    }
}
