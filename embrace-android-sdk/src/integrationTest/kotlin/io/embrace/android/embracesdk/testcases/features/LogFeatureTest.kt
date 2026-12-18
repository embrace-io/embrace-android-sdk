package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.internal.logs.LogExceptionType
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.assertOtelLogReceived
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.assertions.getOtelSeverity
import io.embrace.android.embracesdk.assertions.getSeverityText
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.attrs.isEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.utils.getSafeStackTrace
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.aliases.OtelJavaSeverity
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import java.util.LinkedList
import java.util.Queue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class LogFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private val instrumentedConfig = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(
            bgActivityCapture = true
        )
    )
    private lateinit var logTimestamps: Queue<Long>

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Before
    fun before() {
        logTimestamps = LinkedList()
    }

    @Test
    fun `log info message sent in foreground`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(
                    recordSession {
                        embrace.logMessage("test message")
                    }.actionTimeMs
                )
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertOtelLogReceived(
                    logReceived = log,
                    expectedTimeMs = logTimestamps.remove(),
                    expectedMessage = "test message",
                    expectedSeverityNumber = SeverityNumber.INFO,
                    expectedSeverityText = getSeverityText(Severity.Info),
                    expectedState = "foreground",
                )
            }
        )
    }

    @Test
    fun `log warning message sent in background`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage("test message", Severity.Warning)
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertOtelLogReceived(
                    logReceived = log,
                    expectedMessage = "test message",
                    expectedSeverityNumber = SeverityNumber.WARN,
                    expectedSeverityText = getSeverityText(Severity.Warning),
                    expectedTimeMs = logTimestamps.remove(),
                )
            }
        )
    }

    @Test
    fun `log error message sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage("test message", Severity.Error)
                clock.tick(2000L)

            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertOtelLogReceived(
                    log,
                    expectedMessage = "test message",
                    expectedSeverityNumber = SeverityNumber.ERROR,
                    expectedSeverityText = getSeverityText(Severity.Error),
                    expectedTimeMs = logTimestamps.remove(),
                )
            }
        )
    }

    @Test
    fun `log messages with different severities sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    val expectedMessage = "test message ${severity.name}"
                    embrace.logMessage(expectedMessage, severity)
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsBySeverity(getSingleLogEnvelope())

                Severity.entries.forEach { severity ->
                    val expectedMessage = "test message ${severity.name}"
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = expectedMessage,
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                    )
                }
            }
        )
    }

    @Test
    fun `log messages with different severities and properties sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    val expectedMessage = "test message ${severity.name}"
                    embrace.logMessage(expectedMessage, severity, customProperties)
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsBySeverity(getSingleLogEnvelope())
                Severity.entries.forEach { severity ->
                    val expectedMessage = "test message ${severity.name}"

                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = expectedMessage,
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedProperties = customProperties,
                    )
                }
            })
    }

    @Test
    fun `log exception message sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage(checkNotNull(testException.message), Severity.Error) { setException(testException) }
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertOtelLogReceived(
                    log,
                    expectedMessage = checkNotNull(testException.message),
                    expectedSeverityNumber = SeverityNumber.ERROR,
                    expectedSeverityText = getSeverityText(Severity.Error),
                    expectedTimeMs = logTimestamps.remove(),
                    expectedType = LogExceptionType.Handled.value,
                    expectedExceptionName = testException.javaClass.simpleName,
                    expectedExceptionMessage = checkNotNull(testException.message),
                    expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                    expectedEmbType = "sys.exception",
                )
            },
            otelExportAssertion = {
                val logData = awaitLogs(1) { it.severity == io.opentelemetry.api.logs.Severity.ERROR }.single()
                val attributes = logData.attributes.asMap().mapKeys { it.key.key }
                assertEquals(testException.javaClass.simpleName, attributes[ExceptionAttributes.EXCEPTION_TYPE])
                assertEquals(testException.message, attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
                assertNotNull(attributes[ExceptionAttributes.EXCEPTION_STACKTRACE])
                assertEquals(LogExceptionType.Handled.value, attributes[EmbAndroidAttributes.EMB_EXCEPTION_HANDLING])
            }
        )
    }

    @Test
    fun `log whose action throws after setting an exception is still sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage("payment failed", Severity.Error) {
                    setException(testException)
                    error("app code threw")
                }
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertOtelLogReceived(
                    log,
                    expectedMessage = "payment failed",
                    expectedSeverityNumber = SeverityNumber.ERROR,
                    expectedSeverityText = getSeverityText(Severity.Error),
                    expectedTimeMs = logTimestamps.remove(),
                    expectedType = LogExceptionType.Handled.value,
                    expectedExceptionName = testException.javaClass.simpleName,
                    expectedExceptionMessage = checkNotNull(testException.message),
                    expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                    expectedEmbType = "sys.exception",
                )
            }
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun `deprecated logException whose exception message cannot be read is still sent`() {
        val exception = UnreadableMessageException()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logException(exception)
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertOtelLogReceived(
                    log,
                    expectedMessage = "",
                    expectedSeverityNumber = SeverityNumber.ERROR,
                    expectedSeverityText = getSeverityText(Severity.Error),
                    expectedTimeMs = logTimestamps.remove(),
                    expectedType = LogExceptionType.Handled.value,
                    expectedExceptionName = "UnreadableMessageException",
                    expectedStacktrace = exception.stackTrace.toList(),
                    expectedEmbType = "sys.exception",
                )
                assertNull(log.attributes?.findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
            }
        )
    }

    @Test
    fun `log exception with different severities sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage(checkNotNull(testException.message), Severity.Info) { setException(testException) }
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertOtelLogReceived(
                    log,
                    expectedMessage = checkNotNull(testException.message),
                    expectedSeverityNumber = SeverityNumber.INFO,
                    expectedSeverityText = getSeverityText(Severity.Info),
                    expectedTimeMs = logTimestamps.remove(),
                    expectedType = LogExceptionType.Handled.value,
                    expectedExceptionName = testException.javaClass.simpleName,
                    expectedExceptionMessage = checkNotNull(testException.message),
                    expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                    expectedEmbType = "sys.exception",
                )
            }
        )
    }

    @Test
    fun `log exception with different severities and properties sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    embrace.logMessage(checkNotNull(testException.message), severity, customProperties) {
                        setException(testException)
                    }
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsFromEnvelopes(getLogEnvelopes(Severity.entries.size))

                Severity.entries.forEach { severity ->
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = checkNotNull(testException.message),
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedType = LogExceptionType.Handled.value,
                        expectedExceptionName = testException.javaClass.simpleName,
                        expectedExceptionMessage = checkNotNull(testException.message),
                        expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                        expectedProperties = customProperties,
                        expectedEmbType = "sys.exception",
                    )
                }
            }
        )
    }

    @Test
    fun `log exception with different severities, properties, and custom message sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    val expectedMessage = "test message ${severity.name}"
                    embrace.logMessage(expectedMessage, severity, customProperties) { setException(testException) }
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsFromEnvelopes(getLogEnvelopes(Severity.entries.size))

                Severity.entries.forEach { severity ->
                    val expectedMessage = "test message ${severity.name}"
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = expectedMessage,
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedType = LogExceptionType.Handled.value,
                        expectedExceptionName = testException.javaClass.simpleName,
                        expectedExceptionMessage = checkNotNull(testException.message),
                        expectedStacktrace = testException.getSafeStackTrace()?.toList(),
                        expectedProperties = customProperties,
                        expectedEmbType = "sys.exception",
                    )
                }
            }
        )
    }

    @Test
    fun `log custom stacktrace message sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                logTimestamps.add(clock.now())
                embrace.logMessage("", Severity.Error) { setCustomStacktrace(stacktrace) }
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertOtelLogReceived(
                    log,
                    expectedMessage = "",
                    expectedSeverityNumber = getOtelSeverity(Severity.Error),
                    expectedSeverityText = getSeverityText(Severity.Error),
                    expectedTimeMs = logTimestamps.remove(),
                    expectedType = LogExceptionType.Handled.value,
                    expectedStacktrace = stacktrace.toList(),
                    expectedEmbType = "sys.exception",
                )
            }
        )
    }

    @Test
    fun `log custom stacktrace with different severities sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    embrace.logMessage("", severity) { setCustomStacktrace(stacktrace) }
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsFromEnvelopes(getLogEnvelopes(Severity.entries.size))

                Severity.entries.forEach { severity ->
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = "",
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedType = LogExceptionType.Handled.value,
                        expectedStacktrace = stacktrace.toList(),
                        expectedEmbType = "sys.exception",
                    )
                }
            }
        )
    }

    @Test
    fun `log custom stacktrace with different severities and properties sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    embrace.logMessage("", severity, customProperties) { setCustomStacktrace(stacktrace) }
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsFromEnvelopes(getLogEnvelopes(Severity.entries.size))

                Severity.entries.forEach { severity ->
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = "",
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedType = LogExceptionType.Handled.value,
                        expectedStacktrace = stacktrace.toList(),
                        expectedProperties = customProperties,
                        expectedEmbType = "sys.exception",
                    )
                }
            }
        )
    }

    @Test
    fun `log custom stacktrace with different severities, properties, and custom message sent`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                Severity.entries.forEach { severity ->
                    logTimestamps.add(clock.now())
                    val expectedMessage = "test message ${severity.name}"
                    embrace.logMessage(expectedMessage, severity, customProperties) {
                        setCustomStacktrace(stacktrace)
                    }
                }
                clock.tick(2000L)
            },
            assertAction = {
                val logs = groupLogsFromEnvelopes(getLogEnvelopes(Severity.entries.size))

                Severity.entries.forEach { severity ->
                    val expectedMessage = "test message ${severity.name}"
                    assertOtelLogReceived(
                        logs[severity],
                        expectedMessage = expectedMessage,
                        expectedSeverityNumber = getOtelSeverity(severity),
                        expectedSeverityText = getSeverityText(severity),
                        expectedTimeMs = logTimestamps.remove(),
                        expectedType = LogExceptionType.Handled.value,
                        expectedStacktrace = stacktrace.toList(),
                        expectedProperties = customProperties,
                        expectedEmbType = "sys.exception",
                    )
                }
            }
        )
    }

    @Test
    fun `default maximum number of session and log properties are recorded in log`() {
        val props = buildMap {
            repeat(150) {
                set("prop$it", "val")
            }
        }
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    repeat(150) {
                        embrace.addUserSessionProperty("session-prop$it", "val", PropertyScope.Permanent)
                    }
                    embrace.logMessage("test", Severity.Info, props)
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertEquals(100, log.attributes?.count { it.key?.startsWith("prop") == true })
            },
            otelExportAssertion = {
                val logData = awaitLogs(1) { it.severity == io.opentelemetry.api.logs.Severity.INFO }.single()
                val totalPropsCount = logData.attributes.asMap().filter {
                    it.key.key.startsWith("prop") || it.key.key.isEmbraceAttributeName()
                }.size

                assertEquals(200, totalPropsCount)
            }
        )
    }

    @Test
    fun `log message, attribute keys, values and count are cut at 128, 128, 1024 and 100 as delivered, exported and tracked`() {
        val props = linkedMapOf<String, Any>(
            "test." + "k".repeat(123) to "at-limit-key",
            "test." + "o".repeat(124) to "over-limit-key",
            "test.at-limit-value" to "v".repeat(1024),
            "test.over-limit-value" to "w".repeat(1025),
            ExceptionAttributes.EXCEPTION_STACKTRACE to "s".repeat(5000),
        )
        repeat(145) { props["test.prop$it"] = "val" }
        val expected = mapOf(
            "test." + "k".repeat(123) to "at-limit-key",
            "test." + "o".repeat(120) + "..." to "over-limit-key",
            "test.at-limit-value" to "v".repeat(1024),
            "test.over-limit-value" to "w".repeat(1021) + "...",
            ExceptionAttributes.EXCEPTION_STACKTRACE to "s".repeat(5000),
        ) + (0 until 95).associate { "test.prop$it" to "val" }
        val callerKeys = { key: String -> key.startsWith("test.") || key == ExceptionAttributes.EXCEPTION_STACKTRACE }
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.logMessage("m".repeat(129), Severity.Info, props)
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertEquals("m".repeat(125) + "...", log.body)
                assertEquals(expected, checkNotNull(log.attributes).associate { checkNotNull(it.key) to it.data }.filterKeys(callerKeys))

                val sessionPartSpan = getSingleSessionEnvelope().findSessionPartSpan()
                val appliedLimits = checkNotNull(sessionPartSpan.attributes)
                    .filter { it.key?.startsWith("emb.private.applied_limit.") == true }
                    .associate { checkNotNull(it.key).removePrefix("emb.private.applied_limit.") to it.data }
                assertEquals(
                    mapOf(
                        "info_log.truncate_attributes" to "1",
                        "info_log.truncate_string" to "1",
                        "log_attribute_key.truncate_string" to "1",
                        "log_attribute_value.truncate_string" to "1",
                    ),
                    appliedLimits,
                )
            },
            otelExportAssertion = {
                val logData = awaitLogs(1) { it.severity == io.opentelemetry.api.logs.Severity.INFO }.single()
                assertEquals("m".repeat(125) + "...", logData.bodyValue?.asString())
                assertEquals(expected, logData.attributes.asMap().mapKeys { it.key.key }.filterKeys(callerKeys))
            }
        )
    }

    @Test
    fun `log exception with 100 properties keeps the exception attributes`() {
        val props = (0 until 100).associate { "prop$it" to "val" }
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.logMessage("test", Severity.Error, props) { setException(testException) }
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                val attributes = checkNotNull(log.attributes)
                assertEquals(100, attributes.count { it.key?.startsWith("prop") == true })
                assertEquals(testException.javaClass.simpleName, attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_TYPE))
                assertEquals(testException.message, attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
                assertNotNull(attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_STACKTRACE))
                assertEquals(
                    LogExceptionType.Handled.value,
                    attributes.findAttributeValue(EmbAndroidAttributes.EMB_EXCEPTION_HANDLING),
                )
            }
        )
    }

    @Test
    fun `log exception with more properties than OpenTelemetry's limit keeps the exception attributes and the first 100`() {
        val props = (0 until 405).associate { "a$it" to "val" }
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.logMessage("test", Severity.Error, props) { setException(testException) }
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                val attributes = checkNotNull(log.attributes)
                val kept = attributes.mapNotNull { it.key }.filter { it.matches(Regex("a\\d+")) }.toSet()
                assertEquals((0 until 100).map { "a$it" }.toSet(), kept)
                assertEquals(testException.javaClass.simpleName, attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_TYPE))
                assertEquals(testException.message, attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
                assertNotNull(attributes.findAttributeValue(ExceptionAttributes.EXCEPTION_STACKTRACE))
                assertEquals(
                    LogExceptionType.Handled.value,
                    attributes.findAttributeValue(EmbAndroidAttributes.EMB_EXCEPTION_HANDLING),
                )
            }
        )
    }

    @Test
    fun `a log type passed after 100 properties is kept`() {
        val props = (0 until 100).associate { "prop$it" to "val" } + ("emb.type" to "sys.log")
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.logMessage("test", Severity.Info, props)
                }
            },
            assertAction = {
                val attributes = checkNotNull(getSingleLogEnvelope().data.logs?.single()?.attributes)
                assertEquals("sys.log", attributes.findAttributeValue("emb.type"))
                assertEquals(100, attributes.count { it.key?.startsWith("prop") == true })
            }
        )
    }

    @Test
    fun `exported logs can contain maximum number of session properties`() {
        val maxCustomSessionProps = 200
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(maxUserSessionProperties = maxCustomSessionProps),
            testCaseAction = {
                recordSession {
                    repeat(maxCustomSessionProps + 1) {
                        embrace.addUserSessionProperty("session-prop$it", "val", PropertyScope.Permanent)
                    }
                    embrace.logMessage("test", Severity.Info)
                }
            },
            otelExportAssertion = {
                val logData = awaitLogs(1) { it.severity == io.opentelemetry.api.logs.Severity.INFO }.single()
                val totalPropsCount = logData.attributes.asMap().filter { it.key.key.isEmbraceAttributeName() }.size
                assertEquals(maxCustomSessionProps, totalPropsCount)
            }
        )
    }

    private fun getEmbraceSeverity(severityNumber: Int): Severity {
        return when (severityNumber) {
            OtelJavaSeverity.INFO.severityNumber -> Severity.Info
            OtelJavaSeverity.WARN.severityNumber -> Severity.Warning
            OtelJavaSeverity.ERROR.severityNumber -> Severity.Error
            else -> error("Unexpected severityNumber $severityNumber")
        }
    }

    private fun groupLogsBySeverity(envelope: Envelope<LogPayload>) =
        checkNotNull(envelope.data.logs?.associateBy {
            getEmbraceSeverity(checkNotNull(it.severityNumber))
        })

    /**
     * Groups logs from multiple envelopes by severity.
     * Used for tests where logs are sent immediately (one envelope per log).
     */
    private fun groupLogsFromEnvelopes(envelopes: List<Envelope<LogPayload>>): Map<Severity, Log> =
        envelopes.flatMap { it.data.logs.orEmpty() }.associateBy {
            getEmbraceSeverity(checkNotNull(it.severityNumber))
        }

    private class UnreadableMessageException : RuntimeException() {
        override val message: String
            get() = error("message getter threw")
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private val testException = IllegalArgumentException("nooooooo")
        private val customProperties: Map<String, Any> =
            linkedMapOf(Pair("first", 1), Pair("second", "two"), Pair("third", true))
        private val stacktrace = Thread.currentThread().stackTrace
    }
}
