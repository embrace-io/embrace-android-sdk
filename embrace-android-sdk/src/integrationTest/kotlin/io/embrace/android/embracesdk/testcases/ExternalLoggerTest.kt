@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.arch.attrs.toEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceOtelExportAssertionInterface
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.LogAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.UserAttributes
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ExternalLoggerTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    private val instrumentedConfig = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(
            bgActivityCapture = true,
        ),
        project = FakeProjectConfig(
            appId = "abcde",
            packageName = "my-cool-app"
        )
    )

    private lateinit var logExporter: FakeLogRecordExporter
    private lateinit var embOpenTelemetry: OpenTelemetry
    private lateinit var embLogger: Logger

    @Before
    fun setup() {
        logExporter = FakeLogRecordExporter()
    }

    @Test
    fun `record a log with otel logging API during a session`() {
        var logTime: Long = -1L
        var observedTime: Long = -1L
        var trackStartMs: Long = -1L
        var exportedOTelLog: LogRecordData? = null
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            sdkConfig = {
                setupExporter()
                otel {
                    setResourceAttribute("my-resource-attr", "foo")
                }
            },
            testCaseAction = {
                initializeOTel()
                observedTime = clock.now().millisToNanos()
                clock.tick()
                recordSession {
                    trackStartMs = clock.now()
                    embrace.trackExperiment(id = "checkout-flow", variant = "variant-a", startedAtMs = trackStartMs)
                    logTime = clock.now().millisToNanos()
                    embrace.addUserSessionProperty("session-attr", "blah", PropertyScope.Permanent)
                    embLogger.emit(
                        body = "test",
                        eventName = null,
                        timestamp = logTime,
                        observedTimestamp = observedTime,
                        context = null,
                        severityNumber = SeverityNumber.FATAL,
                        severityText = "DANG",
                    ) {
                        setStringAttribute("foo", "bar")
                        setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoof")
                    }
                    clock.tick(2000L)
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val userSessionId = session.getUserSessionId()
                exportedOTelLog = logExporter.exportedLogs.single()
                with(exportedOTelLog) {
                    assertOTelLogRecord(
                        expectedInstrumentationName = "external-logger",
                        expectedInstrumentationVersion = "1.1.0",
                        expectedResourceAttributes = mapOf(
                            ServiceAttributes.SERVICE_NAME to "my-cool-app",
                            "my-resource-attr" to "foo",
                        ),
                        expectedEventName = null,
                        expectedBody = "test",
                        expectedObservedTimestamp = observedTime,
                        expectedTimestamp = logTime,
                        expectedSpanContext = SpanContext.invalid,
                        expectedSeverityNumber = SeverityNumber.FATAL,
                        expectedSeverityText = "DANG",
                        expectedUserSessionId = userSessionId,
                        expectedSessionPartId = session.getSessionPartId(),
                        expectedProcessState = ProcessState.Foreground,
                        expectedSessionProperties = mapOf("session-attr" to "blah"),
                        expectedAttributes = mapOf("foo" to "bar"),
                    )

                    // the experiments attribute is reserved: the caller-set value is replaced by the real records,
                    // which reach the customer-registered exporter
                    assertEquals(
                        "e:checkout-flow:variant-a:$trackStartMs",
                        attributes[EmbCommonAttributes.EMB_EXPERIMENTS],
                    )
                }
                assertEquals(exportedOTelLog.toEmbracePayload(), getSingleLogEnvelope().getLastLog())
            },
            otelExportAssertion = {
                assertJavaOTelLogRecord(checkNotNull(exportedOTelLog))
            }
        )
    }

    @Test
    fun `record an event with otel logging API in the background with a span parent`() {
        var logTime: Long = -1L
        var observedTime: Long = -1L
        var userSessionId = ""
        var sessionPartId = ""
        var parentContext: SpanContext? = null
        var exportedOTelLog: LogRecordData? = null
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            sdkConfig = {
                setupExporter()
                otel {
                    setResourceAttribute("my-resource-attr", "foo")
                }
            },
            testCaseAction = {
                initializeOTel()
                observedTime = clock.now().millisToNanos()
                clock.tick()
                logTime = clock.now().millisToNanos()
                embrace.addUserSessionProperty("bg-attr", "blah", PropertyScope.Permanent)
                val sessionIds = testRule.services.sessionIdsProvider.getActiveSessionIds()
                userSessionId = sessionIds.userSessionId
                sessionPartId = sessionIds.sessionPartId
                val span = embOpenTelemetry.getTracer("").startSpan("my-span")
                parentContext = span.spanContext
                embLogger.emit(
                    body = "event",
                    eventName = "my.event",
                    timestamp = logTime,
                    observedTimestamp = observedTime,
                    context = Span.storeInContext(Context.root(), span),
                    severityNumber = SeverityNumber.INFO,
                    severityText = "",
                ) {
                    setStringAttribute("foo", "bar")
                }
                clock.tick(2000L)
            },
            assertAction = {
                exportedOTelLog = logExporter.exportedLogs.single()
                with(exportedOTelLog) {
                    assertOTelLogRecord(
                        expectedInstrumentationName = "external-logger",
                        expectedInstrumentationVersion = "1.1.0",
                        expectedResourceAttributes = mapOf(
                            ServiceAttributes.SERVICE_NAME to "my-cool-app",
                            "my-resource-attr" to "foo"
                        ),
                        expectedEventName = "my.event",
                        expectedBody = "event",
                        expectedObservedTimestamp = observedTime,
                        expectedTimestamp = logTime,
                        expectedSpanContext = checkNotNull(parentContext),
                        expectedSeverityNumber = SeverityNumber.INFO,
                        expectedSeverityText = "",
                        expectedUserSessionId = userSessionId,
                        expectedSessionPartId = sessionPartId,
                        expectedProcessState = ProcessState.Background,
                        expectedSessionProperties = mapOf("bg-attr" to "blah"),
                        expectedAttributes = mapOf("foo" to "bar"),
                    )
                }
                assertEquals(exportedOTelLog.toEmbracePayload(), getSingleLogEnvelope().getLastLog())
            },
            otelExportAssertion = {
                assertJavaOTelLogRecord(checkNotNull(exportedOTelLog))
            }
        )
    }

    @Test
    fun `user id is stamped on exported log when set`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeOTel()
                recordSession {
                    embLogger.emit(body = "no-user")
                    embrace.userIdentifier = "user-abc"
                    embLogger.emit(body = "with-user")
                    embrace.userIdentifier = null
                    embLogger.emit(body = "without-user")
                }
            },
            assertAction = {
                val logs = logExporter.exportedLogs.associateBy { checkNotNull(it.body) }
                assertNull(checkNotNull(logs["no-user"]).attributes[UserAttributes.USER_ID])
                assertEquals("user-abc",checkNotNull(logs["with-user"]).attributes[UserAttributes.USER_ID])
                assertNull(checkNotNull(logs["without-user"]).attributes[UserAttributes.USER_ID])
            }
        )
    }

    @Test
    fun `exception passed to the otel logging API is recorded on the exported log`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeOTel()
                recordSession {
                    embLogger.emit(body = "boom", exception = IllegalStateException("kaboom"))
                }
            },
            assertAction = {
                with(logExporter.exportedLogs.single().attributes) {
                    assertEquals(
                        IllegalStateException::class.java.name,
                        get(ExceptionAttributes.EXCEPTION_TYPE)
                    )
                    assertEquals("kaboom", get(ExceptionAttributes.EXCEPTION_MESSAGE))
                    assertNotNull(get(ExceptionAttributes.EXCEPTION_STACKTRACE))
                }
            }
        )
    }

    @Test
    fun `logs from the OpenTelemetry API take the app's attribute limits and keep the SDK's metadata`() {
        val longBody = "b".repeat(10_000)
        val callerKeys = setOf("o".repeat(500), "long-value") + (0 until 148).map { "key$it" } + (0 until 401).map { "full$it" }
        val isCallerKey = { key: String -> key in callerKeys || key == "o".repeat(125) + "..." }
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeOTel()
                recordSession {
                    embLogger.emit(body = longBody) {
                        setStringAttribute("o".repeat(500), "long-key")
                        setStringAttribute("long-value", "w".repeat(5000))
                        repeat(148) { setStringAttribute("key$it", "value") }
                    }
                    embLogger.emit(body = "full") {
                        repeat(401) { setStringAttribute("full$it", "value") }
                    }
                }
            },
            assertAction = {
                // which 100 are kept follows the order the OpenTelemetry implementation hands the attributes over in
                val exported = logExporter.exportedLogs.associateBy { it.body }
                with(checkNotNull(exported[longBody]).attributes.filterKeys(isCallerKey)) {
                    assertEquals(100, size)
                    assertTrue(keys.all { it.length <= 128 })
                    assertTrue(values.all { it.toString().length <= 1024 })
                }
                val delivered = getSingleLogEnvelope().data.logs.orEmpty().associateBy { it.body }
                val deliveredKeys = checkNotNull(delivered[longBody]?.attributes).mapNotNull { it.key }
                assertEquals(100, deliveredKeys.count(isCallerKey))

                val fullLog = checkNotNull(exported["full"]).attributes
                assertEquals(100, fullLog.keys.count(isCallerKey))
                assertTrue(fullLog.containsKey(LogAttributes.LOG_RECORD_UID))

                val appliedLimits = checkNotNull(getSingleSessionEnvelope().findSessionPartSpan().attributes)
                    .filter { it.key?.startsWith("emb.private.applied_limit.") == true }
                    .associate { checkNotNull(it.key).removePrefix("emb.private.applied_limit.") to it.data }
                assertEquals("2", appliedLimits["info_log.truncate_attributes"])
            }
        )
    }

    private fun SdkConfig.setupExporter() {
        otel {
            addLogRecordExporter(logExporter)
        }
    }

    private fun EmbraceActionInterface.initializeOTel() {
        embOpenTelemetry = embrace.getOpenTelemetry()
        embLogger = embOpenTelemetry.loggerProvider.getLogger(name = "external-logger", version = "1.1.0")
    }

    private fun LogRecordData.assertOTelLogRecord(
        expectedInstrumentationName: String,
        expectedInstrumentationVersion: String,
        expectedResourceAttributes: Map<String, String>,
        expectedEventName: String?,
        expectedBody: String,
        expectedObservedTimestamp: Long,
        expectedTimestamp: Long,
        expectedSpanContext: SpanContext,
        expectedSeverityNumber: SeverityNumber,
        expectedSeverityText: String?,
        expectedUserSessionId: String?,
        expectedSessionPartId: String?,
        expectedProcessState: ProcessState,
        expectedSessionProperties: Map<String, String>,
        expectedAttributes: Map<String, String>,
    ) {
        assertEquals(expectedInstrumentationName, instrumentationScopeInfo.name)
        assertEquals(expectedInstrumentationVersion, instrumentationScopeInfo.version)
        val resourceAttributes = resource.attributes.mapValues { it.value.toString() }
        assertNotNull(resourceAttributes[ServiceAttributes.SERVICE_NAME])
        with(resourceAttributes) {
            expectedResourceAttributes.forEach { attr ->
                assertEquals(attr.value, this[attr.key])
            }
        }

        if (expectedEventName != null) {
            assertEquals(expectedEventName, eventName)
        } else {
            assertNull(eventName)
        }
        assertEquals(expectedBody, body)
        assertEquals(expectedObservedTimestamp, observedTimestamp)
        assertEquals(expectedTimestamp, timestamp)
        assertEquals(expectedSpanContext.traceId, spanContext.traceId)
        assertEquals(expectedSpanContext.spanId, spanContext.spanId)
        assertEquals(expectedSpanContext.isValid, spanContext.isValid)
        assertEquals(expectedSeverityNumber.value, severityNumber?.value)
        assertEquals(expectedSeverityText, severityText)
        with(checkNotNull(attributes.mapValues { it.value.toString() })) {
            assertNotNull(filter { it.key == LogAttributes.LOG_RECORD_UID }.size)
            if (expectedUserSessionId != null) {
                assertEquals(expectedUserSessionId, this[EmbSessionAttributes.EMB_USER_SESSION_ID])
            } else {
                assertFalse(containsKey(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
            assertEquals(expectedSessionPartId, this[EmbSessionAttributes.EMB_SESSION_PART_ID])
            assertEquals(expectedProcessState.description, this[EmbSessionAttributes.EMB_STATE])
            assertTrue(containsKey("emb.state.test"))
            expectedSessionProperties.forEach { prop ->
                assertEquals(prop.value, this[prop.key.toEmbraceAttributeName()])
            }
            expectedAttributes.forEach { attr ->
                assertEquals(attr.value, this[attr.key])
            }
        }
    }

    private fun EmbraceOtelExportAssertionInterface.assertJavaOTelLogRecord(expectedOTelLog: LogRecordData) {
        val logId = expectedOTelLog.attributes[LogAttributes.LOG_RECORD_UID].toString()
        val logRecord = awaitLogs(1) { it.attributes.toStringMap()[LogAttributes.LOG_RECORD_UID] == logId }.single()
        with(logRecord) {
            assertEquals(expectedOTelLog.resource.attributes, resource.attributes.toStringMap())
            assertEquals(expectedOTelLog.instrumentationScopeInfo.name, instrumentationScopeInfo.name)
            assertEquals(expectedOTelLog.body, bodyValue?.value)
            assertEquals(expectedOTelLog.observedTimestamp, observedTimestampEpochNanos)
            assertEquals(expectedOTelLog.timestamp, timestampEpochNanos)
            assertEquals(expectedOTelLog.spanContext.spanId, spanContext.spanId)
            assertEquals(expectedOTelLog.spanContext.traceId, spanContext.traceId)
            assertEquals(expectedOTelLog.severityNumber?.value, severity.severityNumber)
            assertEquals(expectedOTelLog.severityText, severityText)
            attributes.toStringMap().forEach { attr ->
                assertEquals(expectedOTelLog.attributes[attr.key].toString(), attr.value)
            }
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
