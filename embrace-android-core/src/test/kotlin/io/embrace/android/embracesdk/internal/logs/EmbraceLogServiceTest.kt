package io.embrace.android.embracesdk.internal.logs

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePayloadStore
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log
import io.embrace.android.embracesdk.internal.config.behavior.REDACTED_LABEL
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.LogConfig
import io.embrace.android.embracesdk.internal.config.resolved.SensitiveKeysConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class EmbraceLogServiceTest {

    private lateinit var logService: LogServiceImpl
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var fakeUserSessionPropertiesService: FakeUserSessionPropertiesService
    private lateinit var fakeConfigService: FakeConfigService
    private lateinit var logLimitingService: LogLimitingService
    private lateinit var payloadStore: FakePayloadStore
    private lateinit var fakeTelemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        fakeConfigService = FakeConfigService(
            config = EmbraceConfig(
                sensitiveKeys = { SensitiveKeysConfig(denylist = { listOf("password") }) },
            ),
        )
        fakeUserSessionPropertiesService = FakeUserSessionPropertiesService()
        destination = FakeTelemetryDestination()
        payloadStore = FakePayloadStore()
        fakeTelemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        logLimitingService = LogLimitingServiceImpl(fakeConfigService)
        logService = createEmbraceLogService()
    }

    private fun createEmbraceLogService() = LogServiceImpl(
        destination = destination,
        configService = fakeConfigService,
        logLimitingService = logLimitingService,
        telemetryService = fakeTelemetryService,
        errorHandler = errorHandler,
    )

    @Test
    fun `sensitive properties are redacted`() {
        // given custom properties with a sensitive key
        val properties = mapOf("password" to "123456", "status" to "success")

        // when logging a message with those properties
        logService.log("message", LogSeverity.Info, properties, ::Log)

        // then the sensitive key is redacted
        val log = destination.logEvents.single()
        val attributes = log.schemaType.attributes()
        assertEquals(REDACTED_LABEL, attributes["password"])
        assertEquals("success", attributes["status"])
    }

    @Test
    fun `logs that exceed the allowed count are not logged`() {
        // given a config with log limits
        val testLogLimit = 5
        fakeConfigService = FakeConfigService(
            config = EmbraceConfig(
                log = {
                    LogConfig(
                        infoLimit = { testLogLimit },
                        warnLimit = { testLogLimit },
                        errorLimit = { testLogLimit },
                    )
                },
            ),
        )
        logLimitingService = LogLimitingServiceImpl(fakeConfigService)
        logService = createEmbraceLogService()

        // when logging exactly the allowed count of each type
        repeat(testLogLimit) {
            logService.log("info", LogSeverity.Info, emptyMap(), ::Log)
            logService.log("warning!", LogSeverity.Warning, emptyMap(), ::Log)
            logService.log("error!", LogSeverity.Error, emptyMap(), ::Log)
        }

        // then the logs are all logged
        assertEquals(testLogLimit * 3, destination.logEvents.size)

        // when logging one more of each type
        logService.log("info", LogSeverity.Info, emptyMap(), ::Log)
        logService.log("warning!", LogSeverity.Warning, emptyMap(), ::Log)
        logService.log("error!", LogSeverity.Error, emptyMap(), ::Log)

        // then the logs are not logged
        assertEquals(testLogLimit * 3, destination.logEvents.size)

        // and the drops are tracked
        assertEquals(3, fakeTelemetryService.appliedLimits.size)
        assertTrue(fakeTelemetryService.appliedLimits.contains("info_log" to AppliedLimitType.Drop))
        assertTrue(fakeTelemetryService.appliedLimits.contains("warning_log" to AppliedLimitType.Drop))
        assertTrue(fakeTelemetryService.appliedLimits.contains("error_log" to AppliedLimitType.Drop))
    }

    @Test
    fun `a max length smaller than 3 does not add ellipsis`() {
        // given a config with a log message limit smaller than 3
        fakeConfigService = FakeConfigService(
            config = EmbraceConfig(log = { LogConfig(maxMessageLength = { 2 }) }),
        )
        logService = createEmbraceLogService()

        // when logging a message that exceeds the limit
        logService.log("message", LogSeverity.Info, emptyMap(), ::Log)

        // then the message is not ellipsized
        val log = destination.logEvents.single()
        assertEquals("me", log.message)
    }

    @Test
    fun `a log message bigger than the max length is trimmed`() {
        // given a config with message limit
        fakeConfigService = FakeConfigService(
            config = EmbraceConfig(log = { LogConfig(maxMessageLength = { 5 }) }),
        )
        logService = createEmbraceLogService()

        // when logging a message that exceeds the limit
        logService.log("abcdef", LogSeverity.Info, emptyMap(), ::Log)

        // then the message is trimmed
        val log = destination.logEvents.single()
        assertEquals("ab...", log.message)

        // and the truncation is tracked
        assertEquals(1, fakeTelemetryService.appliedLimits.size)
        assertEquals("info_log" to AppliedLimitType.TruncateString, fakeTelemetryService.appliedLimits.first())
    }

    @Test
    fun `a trimmed log message does not split a surrogate pair`() {
        fakeConfigService = FakeConfigService(
            config = EmbraceConfig(log = { LogConfig(maxMessageLength = { 5 }) }),
        )
        logService = createEmbraceLogService()
        logService.log("a😀bcdef", LogSeverity.Info, emptyMap(), ::Log)
        assertEquals("a...", destination.logEvents.single().message)
    }

    @Test
    fun `log messages in Unity are trimmed to Unity max length`() {
        // given a config with message limit and app framework Unity
        fakeConfigService = FakeConfigService(
            appFramework = AppFramework.Unity,
            config = EmbraceConfig(log = { LogConfig(maxMessageLength = { 5 }) }),
        )
        logService = createEmbraceLogService()

        // when logging a message that exceeds the logMessageMaximumAllowedLength
        logService.log("abcdef", LogSeverity.Info, emptyMap(), ::Log)

        // then the message is not trimmed
        val log = destination.logEvents.single()
        assertEquals("abcdef", log.message)

        // when logging a message that exceeds the Unity maximum allowed length
        val unityMaxAllowedLength = 16384
        logService.log(
            "a".repeat(unityMaxAllowedLength + 1),
            LogSeverity.Info,
            emptyMap(),
            ::Log,
        )

        // then the message is trimmed
        val anotherLog = destination.logEvents[1]
        assertEquals("a".repeat(unityMaxAllowedLength - 3) + "...", anotherLog.message)
    }

    @Test
    fun `log with NONE exception type is logged`() {
        // given a log with no exception
        val message = "message"

        // when logging the message
        logService.log(message, LogSeverity.Info, emptyMap(), ::Log)

        // then the message is logged
        val log = destination.logEvents.single()
        assertEquals(message, log.message)
    }

    @Test
    fun `get error logs count returns the correct number`() {
        // when logging some error messages
        repeat(5) {
            logService.log("error!", LogSeverity.Error, emptyMap(), ::Log)
        }

        // then the correct number of error logs is returned
        assertEquals(5, logLimitingService.getCount(LogSeverity.Error))
    }

    @Test
    fun `log properties truncated properly`() {
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = tooBigProperties,
            schemaProvider = ::Log,
        )

        // then the message is not ellipsized
        val logProps = destination.logEvents.single().schemaType.attributes().filter { it.key.startsWith("test") }
        assertEquals(truncatedProps, logProps)

        // and the truncations are tracked
        assertTrue(fakeTelemetryService.appliedLimits.contains("info_log" to AppliedLimitType.TruncateAttributes))
        assertTrue(fakeTelemetryService.appliedLimits.contains("log_attribute_key" to AppliedLimitType.TruncateString))
        assertTrue(
            fakeTelemetryService.appliedLimits.contains("log_attribute_value" to AppliedLimitType.TruncateString),
        )
    }

    @Test
    fun `a caller's exception stacktrace is not truncated`() {
        val stacktrace = "a".repeat(5000)
        logService.log(
            message = "message",
            severity = LogSeverity.Error,
            attributes = mapOf(ExceptionAttributes.EXCEPTION_STACKTRACE to stacktrace),
            schemaProvider = ::Log,
        )

        assertEquals(stacktrace, destination.logEvents.single().schemaType.attributes()[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertTrue(fakeTelemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `non-string values keep their type unless their payload string is over the limit`() {
        val bytes = byteArrayOf(1, 2)
        val longList = List(300) { "abcde" }
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = mapOf(
                "long" to 5L,
                "bool" to true,
                "list" to listOf("a", "b"),
                "bytes" to bytes,
                "longList" to longList,
                "longArray" to longList.toTypedArray(),
            ),
            schemaProvider = ::Log,
        )
        val attributes = destination.logEvents.single().schemaType.attributes()
        assertEquals(5L, attributes["long"])
        assertEquals(true, attributes["bool"])
        assertEquals(listOf("a", "b"), attributes["list"])
        assertSame(bytes, attributes["bytes"])
        assertEquals(longList.toString().take(1021) + "...", attributes["longList"])
        assertEquals(longList.toString().take(1021) + "...", attributes["longArray"])
        assertEquals(
            2,
            fakeTelemetryService.appliedLimits.count { it == "log_attribute_value" to AppliedLimitType.TruncateString },
        )
    }

    @Test
    fun `unserializable log values turned into error string`() {
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = mapOf("badvalue" to UnSerializableClass()),
            schemaProvider = ::Log,
        )
        assertEquals("not serializable", destination.logEvents.single().schemaType.attributes()["badvalue"])
    }

    @Test
    fun `a value that fails to stringify keeps the other attributes`() {
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = mapOf("bad" to ThrowingToString(), "exception.stacktrace" to "trace", "status" to "ok"),
            schemaProvider = ::Log,
        )
        val attributes = destination.logEvents.single().schemaType.attributes()
        assertEquals("trace", attributes["exception.stacktrace"])
        assertEquals("ok", attributes["status"])
        assertTrue("bad" !in attributes)
        assertEquals(SdkErrorType.SafeDataCaptureFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `keys that collide after truncation keep the last value and are reported`() {
        val prefix = "k".repeat(200)
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = mapOf("${prefix}1" to "first", "${prefix}2" to "second"),
            schemaProvider = ::Log,
        )
        val attributes = destination.logEvents.single().schemaType.attributes()
        assertEquals("second", attributes[prefix.take(125) + "..."])
        assertTrue(fakeTelemetryService.appliedLimits.contains("log_attribute_key" to AppliedLimitType.Drop))
    }

    @Test
    fun `log properties unchanged if embrace not in use`() {
        fakeConfigService = FakeConfigService(onlyUsingOtelExporters = true)
        logService = createEmbraceLogService()
        logService.log(
            message = "message",
            severity = LogSeverity.Info,
            attributes = tooBigProperties,
            schemaProvider = ::Log,
        )

        // then the message is not ellipsized
        val logProps = destination.logEvents.single().schemaType.attributes().filter { it.key.startsWith("test") }
        assertEquals(tooBigProperties, logProps)
    }

    private class UnSerializableClass

    private class ThrowingToString : java.io.Serializable {
        override fun toString(): String = error("boom")
    }

    companion object {
        private val twoHundredXs = "x".repeat(200)
        private val twoThousandXs = twoHundredXs.repeat(10)

        val tooBigProperties = mutableMapOf<String, String>().apply {
            repeat(150) {
                this["test$it$twoHundredXs"] = twoThousandXs
            }
        }

        val truncatedProps = mutableMapOf<String, String>().apply {
            val expectedValue = twoThousandXs.take(1021) + "..."
            repeat(100) {
                val key = "test$it$twoHundredXs".take(125) + "..."
                this[key] = expectedValue
            }
        }
    }
}
