package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class LogsApiDelegateTest {

    private lateinit var delegate: LogsApiDelegate
    private lateinit var logService: FakeLogService
    private lateinit var telemetryService: FakeInternalTelemetryService

    @Before
    fun setUp() {
        logService = FakeLogService()
        telemetryService = FakeInternalTelemetryService()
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

    @Test
    fun `logMessage defaults to info with no exception`() {
        delegate.logMessage("test")
        val log = logService.loggedMessages.single()
        assertEquals("test", log.message)
        assertEquals(LogSeverity.Info, log.severity)
        assertNull(log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    @Test
    fun `logMessage with exception`() {
        val props = mapOf("foo" to "bar")
        delegate.logMessage("custom_message", Severity.Warning, props) { setException(IllegalStateException("test")) }
        val log = logService.loggedMessages.single()
        assertEquals("custom_message", log.message)
        assertEquals(LogSeverity.Warning, log.severity)
        assertEquals("handled", log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("IllegalStateException", log.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("test", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("bar", log.attributes["foo"])
    }

    @Test
    fun `logMessage leaves out exception fields that cannot be read and sends a null message as empty`() {
        delegate.logMessage("custom_message", Severity.Error) { setException(ThrowingMessageException()) }
        delegate.logMessage("no_stacktrace", Severity.Error) { setException(ThrowingStackTraceException()) }
        delegate.logMessage("no_message", Severity.Error) { setException(IllegalStateException()) }
        val (unreadableMessage, unreadableStacktrace, noMessage) = logService.loggedMessages
        assertEquals("custom_message", unreadableMessage.message)
        assertEquals(LogSeverity.Error, unreadableMessage.severity)
        assertTrue(unreadableMessage.schemaType is SchemaType.Exception)
        assertEquals("handled", unreadableMessage.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("ThrowingMessageException", unreadableMessage.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertNull(unreadableMessage.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(unreadableMessage.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("boom", unreadableStacktrace.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNull(unreadableStacktrace.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("", noMessage.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
    }

    @Test
    fun `logMessage with custom stacktrace`() {
        val props = mapOf("foo" to "bar")
        delegate.logMessage("my message", Severity.Error, props) { setCustomStacktrace(RuntimeException().stackTrace) }
        val log = logService.loggedMessages.single()
        assertEquals("my message", log.message)
        assertEquals(LogSeverity.Error, log.severity)
        assertEquals("handled", log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertNull(log.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("my message", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("bar", log.attributes["foo"])

        delegate.logMessage("", Severity.Error) { setCustomStacktrace(RuntimeException().stackTrace) }
        val empty = logService.loggedMessages.last()
        assertNull(empty.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(empty.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    @Test
    fun `logMessage with an exception that has a null message and a cause`() {
        delegate.logMessage("msg", Severity.Error) { setException(IllegalStateException(null, RuntimeException("cause"))) }
        val log = logService.loggedMessages.single()
        assertEquals("IllegalStateException", log.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    @Test
    fun `logMessage with an empty custom stacktrace`() {
        delegate.logMessage("msg", Severity.Error) { setCustomStacktrace(emptyArray()) }
        val log = logService.loggedMessages.single()
        assertEquals("handled", log.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    @Test
    fun `logMessage with an empty message and an exception`() {
        delegate.logMessage("", Severity.Error) { setException(IllegalStateException("boom")) }
        val log = logService.loggedMessages.single()
        assertEquals("", log.message)
        assertEquals("boom", log.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
    }

    @Test
    fun `logMessage keeps the last of exception or custom stacktrace`() {
        delegate.logMessage("first") {
            setException(IllegalStateException("test"))
            setCustomStacktrace(RuntimeException().stackTrace)
        }
        delegate.logMessage("second") {
            setCustomStacktrace(RuntimeException().stackTrace)
            setException(IllegalStateException("test"))
        }
        val (first, second) = logService.loggedMessages
        assertNull(first.attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("IllegalStateException", second.attributes[ExceptionAttributes.EXCEPTION_TYPE])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated level aliases`() {
        delegate.logInfo("info")
        delegate.logWarning("warning")
        delegate.logError("error")
        val logs = logService.loggedMessages
        assertEquals(listOf("info", "warning", "error"), logs.map { it.message })
        assertEquals(listOf(LogSeverity.Info, LogSeverity.Warning, LogSeverity.Error), logs.map { it.severity })
        logs.forEach { assertNull(it.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING]) }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated logException alias`() {
        val props = mapOf("foo" to "bar")
        delegate.logException(RuntimeException("test"))
        delegate.logException(RuntimeException("test"), Severity.Info, props, "custom_message")
        val (default, custom) = logService.loggedMessages
        assertEquals("test", default.message)
        assertEquals(LogSeverity.Error, default.severity)
        assertEquals("handled", default.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("custom_message", custom.message)
        assertEquals(LogSeverity.Info, custom.severity)
        assertEquals("test", custom.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("bar", custom.attributes["foo"])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated logCustomStacktrace alias`() {
        val props = mapOf("foo" to "bar")
        val stacktrace = RuntimeException("test").stackTrace
        delegate.logCustomStacktrace(stacktrace)
        delegate.logCustomStacktrace(stacktrace, Severity.Info, props, "my message")
        val (default, custom) = logService.loggedMessages
        assertEquals("", default.message)
        assertEquals(LogSeverity.Error, default.severity)
        assertEquals("handled", default.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertNull(default.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("my message", custom.message)
        assertEquals(LogSeverity.Info, custom.severity)
        assertEquals("handled", custom.attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("my message", custom.attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("bar", custom.attributes["foo"])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `attachment too large tracks drop`() {
        val largeAttachment = ByteArray(2 * 1024 * 1024) // 2MB, exceeds 1MB limit
        delegate.logMessage("test", Severity.Info, emptyMap(), largeAttachment)

        assertEquals(1, telemetryService.appliedLimits.size)
        assertEquals("attachment" to AppliedLimitType.Drop, telemetryService.appliedLimits.first())
    }

    @Test
    @Suppress("DEPRECATION")
    fun `attachment over session limit tracks drop`() {
        val attachment = ByteArray(100) // Small valid attachment
        // Log 6 attachments (limit is 5 per session)
        repeat(6) {
            delegate.logMessage("test", Severity.Info, emptyMap(), attachment)
        }

        // The 6th attachment should be dropped
        assertEquals(1, telemetryService.appliedLimits.size)
        assertEquals("attachment" to AppliedLimitType.Drop, telemetryService.appliedLimits.first())
    }

    @Test
    @Suppress("DEPRECATION")
    fun `valid attachment does not track drop`() {
        val attachment = ByteArray(100) // Small valid attachment
        delegate.logMessage("test", Severity.Info, emptyMap(), attachment)

        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    private class ThrowingMessageException : RuntimeException() {
        override val message: String
            get() = error("message getter threw")
    }

    private class ThrowingStackTraceException : RuntimeException("boom") {
        override fun getStackTrace(): Array<StackTraceElement> = throw AssertionError("stacktrace getter threw")
    }
}
