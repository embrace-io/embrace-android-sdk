package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogData
import io.embrace.android.embracesdk.fakes.FakePayloadStore
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SendMode
import io.embrace.android.embracesdk.internal.config.behavior.REDACTED_LABEL
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.SensitiveKeysConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logs.LogLimitingServiceImpl
import io.embrace.android.embracesdk.internal.logs.LogServiceImpl
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentErrorCode
import io.embrace.android.embracesdk.internal.logs.attachments.AttachmentService
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbAttachmentAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

internal class LogsApiDelegateTest {

    private lateinit var delegate: LogsApiDelegate
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var configService: FakeConfigService
    private lateinit var payloadStore: FakePayloadStore
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService

    @Before
    fun setUp() {
        destination = FakeTelemetryDestination()
        configService = FakeConfigService()
        payloadStore = FakePayloadStore()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        delegate = createDelegate()
    }

    @After
    fun tearDown() {
        // guarded SDK errors are swallowed rather than thrown, so a test would not otherwise see them
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    // A real LogServiceImpl, so tests assert on what a log carries when it reaches the destination
    private fun createDelegate(): LogsApiDelegate {
        val initServices = TestInitServices(fakeTelemetryService = telemetryService, otelSdkMode = OtelSdkMode.COMPAT)
        val logService = LogServiceImpl(
            destination = destination,
            configService = configService,
            logLimitingService = LogLimitingServiceImpl(configService),
            telemetryService = telemetryService,
            errorHandler = errorHandler,
        )
        return LogsApiDelegate(
            logService = lazy { logService },
            attachmentService = AttachmentService(),
            errorHandler = errorHandler,
            payloadStore = payloadStore,
            serializer = initServices.jsonSerializer,
            telemetryService = telemetryService,
        )
    }

    @Test
    fun `logMessage defaults to info with no exception`() {
        delegate.logMessage("test")
        val log = destination.logEvents.single()
        assertEquals("test", log.message)
        assertEquals(LogSeverity.Info, log.severity)
        assertEquals("sys.log", log.schemaType.telemetryType.value)
        assertNull(log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    @Test
    fun `logMessage with exception`() {
        val props = mapOf("foo" to "bar")
        delegate.logMessage("custom_message", Severity.Warning, props) { setException(IllegalStateException("test")) }
        val log = destination.logEvents.single()
        assertEquals("custom_message", log.message)
        assertEquals(LogSeverity.Warning, log.severity)
        assertEquals("sys.exception", log.schemaType.telemetryType.value)
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("IllegalStateException", log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("test", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("bar", log.attrs["foo"])
    }

    @Test
    fun `logMessage leaves out exception fields that cannot be read and sends a null message as empty`() {
        delegate.logMessage("custom_message", Severity.Error) { setException(ThrowingMessageException()) }
        delegate.logMessage("no_stacktrace", Severity.Error) { setException(ThrowingStackTraceException()) }
        delegate.logMessage("no_message", Severity.Error) { setException(IllegalStateException()) }
        val (unreadableMessage, unreadableStacktrace, noMessage) = destination.logEvents
        assertEquals("custom_message", unreadableMessage.message)
        assertEquals(LogSeverity.Error, unreadableMessage.severity)
        assertEquals("sys.exception", unreadableMessage.schemaType.telemetryType.value)
        assertEquals("handled", unreadableMessage.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("ThrowingMessageException", unreadableMessage.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertNull(unreadableMessage.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(unreadableMessage.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("boom", unreadableStacktrace.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNull(unreadableStacktrace.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("", noMessage.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
    }

    @Test
    fun `logMessage with custom stacktrace`() {
        val props = mapOf("foo" to "bar")
        delegate.logMessage("my message", Severity.Error, props) { setCustomStacktrace(RuntimeException().stackTrace) }
        val log = destination.logEvents.single()
        assertEquals("my message", log.message)
        assertEquals(LogSeverity.Error, log.severity)
        assertEquals("sys.exception", log.schemaType.telemetryType.value)
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertNull(log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("my message", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("bar", log.attrs["foo"])

        delegate.logMessage("", Severity.Error) { setCustomStacktrace(RuntimeException().stackTrace) }
        val empty = destination.logEvents.last()
        assertNull(empty.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(empty.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    @Test
    fun `logMessage with an exception that has a null message and a cause`() {
        delegate.logMessage("msg", Severity.Error) { setException(IllegalStateException(null, RuntimeException("cause"))) }
        val log = destination.logEvents.single()
        assertEquals("IllegalStateException", log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    @Test
    fun `logMessage with an empty custom stacktrace`() {
        delegate.logMessage("msg", Severity.Error) { setCustomStacktrace(emptyArray()) }
        val log = destination.logEvents.single()
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    @Test
    fun `logMessage with an empty message and an exception`() {
        delegate.logMessage("", Severity.Error) { setException(IllegalStateException("boom")) }
        val log = destination.logEvents.single()
        assertEquals("", log.message)
        assertEquals("boom", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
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
        val (first, second) = destination.logEvents
        assertNull(first.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("IllegalStateException", second.attrs[ExceptionAttributes.EXCEPTION_TYPE])
    }

    @Test
    fun `schema type follows the caller's emb type and exception handling attributes`() {
        val type = "emb.type"
        val sendModeKey = EmbSessionAttributes.EMB_PRIVATE_SEND_MODE
        val handling = EmbAndroidAttributes.EMB_EXCEPTION_HANDLING
        val cases = listOf(
            emptyMap<String, Any>() to ("sys.log" to SendMode.Default),
            mapOf(handling to "handled") to ("sys.exception" to SendMode.Immediate),
            mapOf(handling to "unhandled") to ("sys.exception" to SendMode.Immediate),
            mapOf(handling to "other") to ("sys.log" to SendMode.Default),
            mapOf(type to "a.b") to ("a.b" to SendMode.Default),
            mapOf(type to "a.b", sendModeKey to "immediate") to ("a.b" to SendMode.Immediate),
            mapOf(type to "a.b", sendModeKey to "defer") to ("a.b" to SendMode.Defer),
            mapOf(type to "a.b", handling to "handled") to ("a.b" to SendMode.Default),
            mapOf(type to "abc") to ("sys.log" to SendMode.Default),
            mapOf(type to "a.b.c") to ("sys.log" to SendMode.Default),
        )
        cases.forEach { (attributes, _) -> delegate.logMessage("msg", Severity.Info, attributes) }
        delegate.logMessage("msg", Severity.Error, mapOf(type to "a.b")) { setException(IllegalStateException("test")) }

        val expected = cases.map { it.second } + ("a.b" to SendMode.Default)
        val actual = destination.logEvents.map { it.schemaType.telemetryType }.map { it.value to it.sendMode }
        assertEquals(expected, actual)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `an sdk attribute replaces a caller attribute with the same key`() {
        val callerValues = mapOf(
            ExceptionAttributes.EXCEPTION_TYPE to "caller-type",
            ExceptionAttributes.EXCEPTION_MESSAGE to "caller-message",
            ExceptionAttributes.EXCEPTION_STACKTRACE to "caller-stacktrace",
            EmbAndroidAttributes.EMB_EXCEPTION_HANDLING to "unhandled",
            EmbAttachmentAttributes.EMB_ATTACHMENT_ID to "caller-id",
            EmbAttachmentAttributes.EMB_ATTACHMENT_URL to "caller-url",
            EmbAttachmentAttributes.EMB_ATTACHMENT_ERROR_CODE to "caller-code",
            EmbAttachmentAttributes.EMB_ATTACHMENT_SIZE to "caller-size",
        )
        delegate.logMessage("msg", Severity.Error, callerValues) { setException(IllegalStateException("test")) }
        delegate.logMessage("msg", Severity.Error, callerValues, "sdk-id", "https://example.com/a")
        delegate.logMessage("msg", Severity.Error, callerValues, ByteArray(10))

        val (exceptionLog, userHostedLog, embraceHostedLog) = destination.logEvents
        assertEquals("IllegalStateException", exceptionLog.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("test", exceptionLog.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        val stacktrace = exceptionLog.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE] as String
        assertTrue(stacktrace.contains("LogsApiDelegateTest"))
        assertEquals("handled", exceptionLog.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("sdk-id", userHostedLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_ID])
        assertEquals("https://example.com/a", userHostedLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_URL])
        assertEquals(AttachmentErrorCode.Unknown.value, userHostedLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_ERROR_CODE])
        assertEquals("10", embraceHostedLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_SIZE])
        assertEquals(payloadStore.storedAttachments.single().data.first, embraceHostedLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_ID])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `a caller map that throws drops the log and its attachment`() {
        val throwing = object : AbstractMap<String, Any>() {
            override val entries: Set<Map.Entry<String, Any>>
                get() = error("boom")
        }
        delegate.logMessage("msg", Severity.Error, throwing) { setException(IllegalStateException("test")) }
        delegate.logMessage("msg", Severity.Error, throwing, ByteArray(10))

        assertTrue(destination.logEvents.isEmpty())
        assertTrue(payloadStore.storedAttachments.isEmpty())
        assertEquals(List(2) { SdkErrorType.PublicApiFail.toString() }, errorHandler.sdkErrorMessages.map { it.msg })
        errorHandler.sdkErrorMessages.clear()
    }

    @Test
    fun `the schema type and the attributes come from one read of the caller map`() {
        // reads as handled once, then as empty, as if another thread cleared it mid-call
        val changing = object : AbstractMap<String, Any>() {
            private var reads = 0
            override val size: Int = 1
            override val entries: Set<Map.Entry<String, Any>>
                get() = if (reads++ == 0) mapOf(EmbAndroidAttributes.EMB_EXCEPTION_HANDLING to "handled").entries else emptySet()
        }
        delegate.logMessage("msg", Severity.Error, changing)

        val log = destination.logEvents.single()
        assertEquals("sys.exception", log.schemaType.telemetryType.value)
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
    }

    @Test
    fun `logs sent only to otel exporters keep every caller and sdk attribute`() {
        configService.onlyUsingOtelExporters = true
        delegate = createDelegate()
        val props = (0 until 150).associate { "prop$it" to "value" }
        delegate.logMessage("msg", Severity.Error, props) { setException(IllegalStateException("test")) }

        val log = destination.logEvents.single()
        assertEquals(props, log.attrs.filterKeys { it.startsWith("prop") })
        assertEquals("IllegalStateException", log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("test", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `sdk attributes do not count toward the caller attribute limit`() {
        val hundred = (0 until 100).associate { "prop$it" to "value" }
        val hundredAndOne = (0 until 101).associate { "prop$it" to "value" }
        delegate.logMessage("msg", Severity.Error, hundred) { setException(IllegalStateException("test")) }
        assertTrue(telemetryService.appliedLimits.isEmpty())
        delegate.logMessage("msg", Severity.Error, hundredAndOne) { setException(IllegalStateException("test")) }

        destination.logEvents.forEach { log ->
            assertEquals(hundred, log.attrs.filterKeys { it.startsWith("prop") })
            assertEquals("IllegalStateException", log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
            assertEquals("test", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
            assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
            assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        }
        assertEquals(listOf("error_log" to AppliedLimitType.TruncateAttributes), telemetryService.appliedLimits)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `sdk attributes are not redacted`() {
        configService = FakeConfigService(
            config = EmbraceConfig(
                sensitiveKeys = {
                    SensitiveKeysConfig(
                        denylist = { listOf(ExceptionAttributes.EXCEPTION_MESSAGE, EmbAttachmentAttributes.EMB_ATTACHMENT_URL) },
                    )
                },
            ),
        )
        delegate = createDelegate()
        delegate.logMessage("msg", Severity.Error) { setException(IllegalStateException("test")) }
        delegate.logMessage("msg", Severity.Error, mapOf(ExceptionAttributes.EXCEPTION_MESSAGE to "caller"))
        delegate.logMessage("msg", Severity.Error, emptyMap(), UUID.randomUUID().toString(), "https://example.com/a")

        val (exceptionLog, callerLog, attachmentLog) = destination.logEvents
        assertEquals("test", exceptionLog.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals(REDACTED_LABEL, callerLog.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("https://example.com/a", attachmentLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_URL])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `sdk attribute values are not truncated`() {
        val longMessage = "m".repeat(2000)
        val longUrl = "https://example.com/" + "u".repeat(2000)
        delegate.logMessage("msg", Severity.Error) { setException(IllegalStateException(longMessage)) }
        delegate.logMessage("msg", Severity.Error, emptyMap(), UUID.randomUUID().toString(), longUrl)
        delegate.logMessage(longMessage, Severity.Error) { setCustomStacktrace(RuntimeException().stackTrace) }

        val (exceptionLog, attachmentLog, customStacktraceLog) = destination.logEvents
        assertEquals(longMessage, exceptionLog.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals(longUrl, attachmentLog.attrs[EmbAttachmentAttributes.EMB_ATTACHMENT_URL])
        assertEquals(longMessage, customStacktraceLog.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertTrue(telemetryService.appliedLimits.none { it.first == "log_attribute_value" })
    }

    @Test
    fun `a caller attribute takes no slot when the sdk replaces it and is kept when the sdk has no value for it`() {
        val shadowed = ExceptionAttributes.EXCEPTION_MESSAGE to "c".repeat(2000)
        // first, so a shadowed value left in the caller's map would take a slot and evict prop99
        val props = mapOf(shadowed) + (0 until 100).associate { "prop$it" to "value" }
        delegate.logMessage("msg", Severity.Error, props) { setException(IllegalStateException("test")) }
        delegate.logMessage("", Severity.Error, mapOf(ExceptionAttributes.EXCEPTION_MESSAGE to "caller-message")) {
            setCustomStacktrace(RuntimeException().stackTrace)
        }
        delegate.logMessage("msg", Severity.Error, mapOf(ExceptionAttributes.EXCEPTION_STACKTRACE to "caller-stacktrace")) {
            setException(ThrowingStackTraceException())
        }

        val (log, noSdkMessage, noSdkStacktrace) = destination.logEvents
        assertEquals(100, log.attrs.keys.count { it.startsWith("prop") })
        assertEquals("test", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertTrue(telemetryService.appliedLimits.isEmpty())
        assertEquals("caller-message", noSdkMessage.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("caller-stacktrace", noSdkStacktrace.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
    }

    @Test
    fun `sdk attributes survive when the caller attributes cannot be sanitized`() {
        // throws inside the guard around the whole caller map, which then yields no caller attributes
        val throwingTelemetry = object : InternalTelemetryService by telemetryService {
            override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
                check(limitType != AppliedLimitType.TruncateAttributes)
                telemetryService.trackAppliedLimit(telemetryType, limitType)
            }
        }
        val logService = LogServiceImpl(
            destination = destination,
            configService = configService,
            logLimitingService = LogLimitingServiceImpl(configService),
            telemetryService = throwingTelemetry,
            errorHandler = errorHandler,
        )
        delegate = LogsApiDelegate(
            logService = lazy { logService },
            attachmentService = AttachmentService(),
            errorHandler = errorHandler,
            payloadStore = payloadStore,
            serializer = TestInitServices(fakeTelemetryService = telemetryService, otelSdkMode = OtelSdkMode.COMPAT).jsonSerializer,
            telemetryService = telemetryService,
        )
        val props = (0 until 101).associate { "prop$it" to "value" }
        delegate.logMessage("msg", Severity.Error, props) { setException(IllegalStateException("test")) }

        val log = destination.logEvents.single()
        assertTrue(log.attrs.keys.none { it.startsWith("prop") })
        assertEquals("IllegalStateException", log.attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("test", log.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(log.attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals("handled", log.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals(listOf(SdkErrorType.SafeDataCaptureFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
        errorHandler.sdkErrorMessages.clear()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated level aliases`() {
        delegate.logInfo("info")
        delegate.logWarning("warning")
        delegate.logError("error")
        val logs = destination.logEvents
        assertEquals(listOf("info", "warning", "error"), logs.map { it.message })
        assertEquals(listOf(LogSeverity.Info, LogSeverity.Warning, LogSeverity.Error), logs.map { it.severity })
        logs.forEach { assertNull(it.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING]) }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated logException alias`() {
        val props = mapOf("foo" to "bar")
        delegate.logException(RuntimeException("test"))
        delegate.logException(RuntimeException("test"), Severity.Info, props, "custom_message")
        val (default, custom) = destination.logEvents
        assertEquals("test", default.message)
        assertEquals(LogSeverity.Error, default.severity)
        assertEquals("handled", default.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("custom_message", custom.message)
        assertEquals(LogSeverity.Info, custom.severity)
        assertEquals("test", custom.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("bar", custom.attrs["foo"])
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated logCustomStacktrace alias`() {
        val props = mapOf("foo" to "bar")
        val stacktrace = RuntimeException("test").stackTrace
        delegate.logCustomStacktrace(stacktrace)
        delegate.logCustomStacktrace(stacktrace, Severity.Info, props, "my message")
        val (default, custom) = destination.logEvents
        assertEquals("", default.message)
        assertEquals(LogSeverity.Error, default.severity)
        assertEquals("handled", default.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertNull(default.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("my message", custom.message)
        assertEquals(LogSeverity.Info, custom.severity)
        assertEquals("handled", custom.attrs[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
        assertEquals("my message", custom.attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals("bar", custom.attrs["foo"])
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

private val FakeLogData.attrs: Map<String, Any>
    get() = schemaType.attributes()
