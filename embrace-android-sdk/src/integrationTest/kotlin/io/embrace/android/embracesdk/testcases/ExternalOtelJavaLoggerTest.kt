package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.fakes.FakeOtelJavaLogRecordExporter
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.arch.attrs.toEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.otel.java.addJavaLogRecordExporter
import io.embrace.android.embracesdk.otel.java.addJavaLogRecordProcessor
import io.embrace.android.embracesdk.otel.java.getJavaOpenTelemetry
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.opentelemetry.kotlin.aliases.OtelJavaContext
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordProcessor
import io.opentelemetry.kotlin.aliases.OtelJavaLogger
import io.opentelemetry.kotlin.aliases.OtelJavaOpenTelemetry
import io.opentelemetry.kotlin.aliases.OtelJavaSeverity
import io.opentelemetry.kotlin.aliases.OtelJavaSpanContext
import io.opentelemetry.kotlin.semconv.LogAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.TimeUnit

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ExternalOtelJavaLoggerTest(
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

    private lateinit var logExporter: FakeOtelJavaLogRecordExporter
    private lateinit var embOpenTelemetry: OtelJavaOpenTelemetry
    private lateinit var otelLogger: OtelJavaLogger

    @Before
    fun setup() {
        logExporter = FakeOtelJavaLogRecordExporter()
    }

    @Test
    fun `record a log with java otel logging API during a session`() {
        var logTime: Long = -1L
        var observedTime: Long = -1L
        var exportedOTelLog: OtelJavaLogRecordData?
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            preSdkStartAction = {
                setupExporter()
                embrace.setResourceAttribute("my-resource-attr", "foo")
            },
            testCaseAction = {
                initializeOTel()
                observedTime = clock.now().millisToNanos()
                clock.tick()
                recordSession {
                    logTime = clock.now().millisToNanos()
                    embrace.addUserSessionProperty("session-attr", "blah", PropertyScope.PERMANENT)
                    otelLogger
                        .logRecordBuilder()
                        .setBody("test")
                        .setTimestamp(logTime, TimeUnit.NANOSECONDS)
                        .setObservedTimestamp(observedTime, TimeUnit.NANOSECONDS)
                        .setSeverity(OtelJavaSeverity.FATAL)
                        .setSeverityText("DANG")
                        .setAttribute("foo", "bar")
                        .emit()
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
                            "my-resource-attr" to "foo"),
                        expectedEventName = null,
                        expectedBody = "test",
                        expectedObservedTimestamp = observedTime,
                        expectedTimestamp = logTime,
                        expectedSpanContext = OtelJavaSpanContext.getInvalid(),
                        expectedSeverity = OtelJavaSeverity.FATAL,
                        expectedSeverityText = "DANG",
                        expectedUserSessionId = userSessionId,
                        expectedSessionPartId = session.getSessionPartId(),
                        expectedProcessState = ProcessState.FOREGROUND,
                        expectedSessionProperties = mapOf("session-attr" to "blah"),
                        expectedAttributes = mapOf("foo" to "bar"),
                    )
                }
                getSingleLogEnvelope().getLastLog().assertExpected(exportedOTelLog)
            }
        )
    }

    @Test
    fun `record an event with java otel logging API in the background with a span parent`() {
        var logTime: Long = -1L
        var observedTime: Long = -1L
        var userSessionId = ""
        var sessionPartId = ""
        var parentContext: OtelJavaSpanContext? = null
        var exportedOTelLog: OtelJavaLogRecordData?
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            preSdkStartAction = {
                setupExporter()
                embrace.setResourceAttribute("my-resource-attr", "foo")
            },
            testCaseAction = {
                initializeOTel()
                observedTime = clock.now().millisToNanos()
                clock.tick()
                logTime = clock.now().millisToNanos()
                embrace.addUserSessionProperty("bg-attr", "blah", PropertyScope.PERMANENT)
                val sessionIds = testRule.services.sessionIdsProvider.getActiveSessionIds()
                userSessionId = sessionIds.userSessionId
                sessionPartId = sessionIds.sessionPartId
                val span = embOpenTelemetry.getTracer("").spanBuilder("my-span").startSpan()
                val logContext = span.storeInContext(OtelJavaContext.root())
                parentContext = span.spanContext
                otelLogger
                    .logRecordBuilder()
                    .setEventName("my.event")
                    .setBody("event")
                    .setTimestamp(logTime, TimeUnit.NANOSECONDS)
                    .setObservedTimestamp(observedTime, TimeUnit.NANOSECONDS)
                    .setSeverity(OtelJavaSeverity.INFO)
                    .setContext(logContext)
                    .setAttribute("foo", "bar")
                    .emit()
                span.end()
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
                            "my-resource-attr" to "foo"),
                        expectedEventName = "my.event",
                        expectedBody = "event",
                        expectedObservedTimestamp = observedTime,
                        expectedTimestamp = logTime,
                        expectedSpanContext = checkNotNull(parentContext),
                        expectedSeverity = OtelJavaSeverity.INFO,
                        expectedSeverityText = null,
                        expectedUserSessionId = userSessionId,
                        expectedSessionPartId = sessionPartId,
                        expectedProcessState = ProcessState.BACKGROUND,
                        expectedSessionProperties = mapOf("bg-attr" to "blah"),
                        expectedAttributes = mapOf("foo" to "bar"),
                    )
                }
                getSingleLogEnvelope().getLastLog().assertExpected(exportedOTelLog)
            },
        )
    }

    @Test
    fun `java log without a timestamp is delivered at its observed time`() {
        val emitTimes = mutableMapOf<String, Long>()
        val processedTimestamps = mutableMapOf<String?, Long>()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            preSdkStartAction = {
                setupExporter()
                embrace.addJavaLogRecordProcessor(
                    OtelJavaLogRecordProcessor { _, log ->
                        val data = log.toLogRecordData()
                        processedTimestamps[data.bodyValue?.asString()] = data.timestampEpochNanos
                    }
                )
            },
            testCaseAction = {
                initializeOTel()
                recordSession {
                    emitTimes["no-timestamp"] = clock.now().millisToNanos()
                    otelLogger.logRecordBuilder().setBody("no-timestamp").emit()
                    clock.tick()
                    emitTimes["zero-timestamp"] = clock.now().millisToNanos()
                    otelLogger.logRecordBuilder().setBody("zero-timestamp").setTimestamp(0L, TimeUnit.NANOSECONDS).emit()
                }
            },
            assertAction = {
                val exportedLogs = logExporter.exportedLogs.associateBy { it.bodyValue?.asString() }
                val envelope = getSingleLogEnvelope()
                emitTimes.forEach { (body, emitTime) ->
                    val exported = checkNotNull(exportedLogs[body])
                    assertEquals(emitTime, exported.observedTimestampEpochNanos)
                    assertEquals(emitTime, envelope.getLogs { it.body == body }.single().timeUnixNano)
                    // processors and exporters still see the timestamp as missing
                    assertEquals(0L, processedTimestamps.getValue(body))
                    assertEquals(0L, exported.timestampEpochNanos)
                }
            }
        )
    }

    private fun EmbracePreSdkStartInterface.setupExporter() {
        embrace.addJavaLogRecordExporter(logExporter)
    }

    private fun EmbraceActionInterface.initializeOTel() {
        embOpenTelemetry = embrace.getJavaOpenTelemetry()
        otelLogger = embOpenTelemetry
            .logsBridge
            .loggerBuilder("external-logger")
            .setInstrumentationVersion("1.1.0")
            .build()
    }

    private fun OtelJavaLogRecordData.assertOTelLogRecord(
        expectedInstrumentationName: String,
        expectedInstrumentationVersion: String,
        expectedResourceAttributes: Map<String, String>,
        expectedEventName: String?,
        expectedBody: String,
        expectedObservedTimestamp: Long,
        expectedTimestamp: Long,
        expectedSpanContext: OtelJavaSpanContext,
        expectedSeverity: OtelJavaSeverity,
        expectedSeverityText: String?,
        expectedUserSessionId: String?,
        expectedSessionPartId: String?,
        expectedProcessState: ProcessState,
        expectedSessionProperties: Map<String, String>,
        expectedAttributes: Map<String, String>,
    ) {
        assertEquals(expectedInstrumentationName, instrumentationScopeInfo.name)
        assertEquals(expectedInstrumentationVersion, instrumentationScopeInfo.version)
        val resourceAttributes = resource.attributes.toStringMap()
        assertNotNull(resourceAttributes[ServiceAttributes.SERVICE_NAME])
        with(resourceAttributes) {
            expectedResourceAttributes.forEach { attr ->
                assertEquals(attr.value, this[attr.key])
            }
        }

        // OtelJavaLogRecordBuilderAdapter has a bug and isn't passing through the event name - uncomment when fixed

//        if (expectedEventName != null) {
//            assertEquals(expectedEventName, eventName)
//        } else {
//            assertNull(eventName)
//        }

        assertEquals(expectedBody, bodyValue?.value)
        assertEquals(expectedObservedTimestamp, observedTimestampEpochNanos)
        assertEquals(expectedTimestamp, timestampEpochNanos)
        // Compare traceId, spanId, and isSampled: OTel 1.60+ sets a RANDOM bit in traceFlags for
        // randomly-generated trace IDs, but log records don't always propagate all flag bits.
        assertEquals(expectedSpanContext.traceId, spanContext.traceId)
        assertEquals(expectedSpanContext.spanId, spanContext.spanId)
        if (expectedSpanContext.isValid || otelSdkMode == OtelSdkMode.COMPAT) {
            assertEquals(expectedSpanContext.isSampled, spanContext.isSampled)
        }
        assertEquals(expectedSeverity.severityNumber, severity?.severityNumber)
        assertEquals(expectedSeverityText, severityText)
        with(checkNotNull(attributes.toStringMap())) {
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

    private fun Log.assertExpected(expectedOtelJavaLogRecordData: OtelJavaLogRecordData) {
        assertEquals(expectedOtelJavaLogRecordData.bodyValue?.value, body)
        assertEquals(expectedOtelJavaLogRecordData.timestampEpochNanos, timeUnixNano)
        assertEquals(expectedOtelJavaLogRecordData.spanContext.spanId, spanId ?: OtelJavaSpanContext.getInvalid().spanId)
        assertEquals(expectedOtelJavaLogRecordData.spanContext.traceId, traceId ?: OtelJavaSpanContext.getInvalid().traceId)
        assertEquals(expectedOtelJavaLogRecordData.severity?.severityNumber, severityNumber)
        assertEquals(expectedOtelJavaLogRecordData.severityText, severityText)
        val expectedAttributes = expectedOtelJavaLogRecordData.attributes.toStringMap()
        checkNotNull(attributes).forEach { attr ->
            assertEquals(expectedAttributes[attr.key], attr.data)
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
