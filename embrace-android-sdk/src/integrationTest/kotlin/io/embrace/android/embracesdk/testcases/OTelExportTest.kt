package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogWithAttributeValue
import io.embrace.android.embracesdk.config.OTelConfig
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeOtelJavaLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeOtelJavaLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeOtelJavaSpanExporter
import io.embrace.android.embracesdk.fakes.FakeOtelJavaSpanProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.otel.java.addJavaLogRecordExporter
import io.embrace.android.embracesdk.otel.java.addJavaLogRecordProcessor
import io.embrace.android.embracesdk.otel.java.addJavaSpanExporter
import io.embrace.android.embracesdk.otel.java.addJavaSpanProcessor
import io.embrace.android.embracesdk.semconv.EmbNetworkRequestAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.HttpAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class OTelExportTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `session part span exported to user-supplied exporter`() {
        val fakeSpanExporter = FakeSpanExporter()
        testRule.runTest(
            sdkConfig = {
                otel {
                    setResourceAttribute(ServiceAttributes.SERVICE_NAME, "my.app")
                    setResourceAttribute("test", "foo")
                    addSpanExporter(fakeSpanExporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan("test-span").stop()
                }
            },
            assertAction = {
                assertNotNull(getSingleSessionEnvelope())
                val exportedSpans = fakeSpanExporter.exportedSpans.associateBy { it.name }
                assertNotNull(exportedSpans["emb-session"])
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "test-span" }
                with(span.single()) {
                    assertEquals("my.app", resource.attributes.toStringMap()[ServiceAttributes.SERVICE_NAME])
                    assertEquals("foo", resource.attributes.asMap().filter { it.key.key == "test" }.values.single())
                }
            }
        )
    }

    @Test
    fun `network request span exports typed attributes`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.recordNetworkRequest("https://embrace.io", HttpMethod.Get, 1692201601000L, 1692201603000L) {
                        w3cTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
                        completed(200) {
                            bytesSent = 100
                            bytesReceived = 1000
                        }
                    }
                }
            },
            otelExportAssertion = {
                val attrs = awaitSpansWithType(1, EmbType.Performance.Network).single()
                    .attributes.asMap().mapKeys { it.key.key }
                assertEquals(200L, attrs[HttpAttributes.HTTP_RESPONSE_STATUS_CODE])
                assertEquals(100L, attrs[HttpAttributes.HTTP_REQUEST_BODY_SIZE])
                assertEquals(1000L, attrs[HttpAttributes.HTTP_RESPONSE_BODY_SIZE])
                assertEquals(true, attrs[EmbNetworkRequestAttributes.EMB_FORWARD_TELEMETRY])
            }
        )
    }

    @Test
    fun `a SpanExporter added through config that escaped start won't be used`() {
        val fakeSpanExporter = FakeSpanExporter()
        lateinit var escapedConfig: OTelConfig

        testRule.runTest(
            sdkConfig = {
                otel {
                    escapedConfig = this
                }
            },
            testCaseAction = {
                escapedConfig.addSpanExporter(fakeSpanExporter)
                recordSession {
                    embrace.startSpan("test").stop()
                }
            },
            assertAction = {
                assertNotNull(getSingleSessionEnvelope())
                assertTrue(fakeSpanExporter.exportedSpans.isEmpty())
            }
        )
    }

    @Test
    fun `log record exported to user-supplied LogRecordExporter`() {
        var logTimestampNanos = 0L

        testRule.runTest(
            sdkConfig = {
                otel {
                    setResourceAttribute(ServiceAttributes.SERVICE_NAME, "my.app")
                    setResourceAttribute("test", "foo")
                }
            },
            testCaseAction = {
                recordSession {
                    logTimestampNanos = clock.now().millisToNanos()
                    embrace.logMessage("test message", Severity.Info)
                }
            },
            otelExportAssertion = {
                val log = awaitLogs(1) {
                    it.attributes.toStringMap().containsKey(EmbType.System.Log.key)
                }
                with(log.single()) {
                    assertEquals("test message", body.asString())
                    assertEquals(logTimestampNanos, timestampEpochNanos)
                    assertEquals(logTimestampNanos, observedTimestampEpochNanos)
                    assertEquals("my.app", resource.attributes.toStringMap()[ServiceAttributes.SERVICE_NAME])
                    assertEquals("foo", resource.attributes.asMap().filter { it.key.key == "test" }.values.single())
                }
            }
        )
    }

    @Test
    fun `span exported to user-supplied SpanProcessor`() {
        val processor = FakeSpanProcessor()
        val spanName = "test-processor-span"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addSpanProcessor(processor)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                assertTrue(processor.startedSpanNames.contains(spanName))
                assertTrue(processor.endedSpanNames.contains(spanName))
            }
        )
    }

    @Test
    fun `log record exported to user-supplied LogRecordProcessor`() {
        val processor = FakeLogRecordProcessor()
        val logMessage = "test-processor-log"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addLogRecordProcessor(processor)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage(logMessage, Severity.Info)
                }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.body.asString() == logMessage }
                assertTrue(processor.processedLogBodies.contains(logMessage))
            }
        )
    }

    @Test
    fun `the app's log processors see each log with Embrace's limits applied, as a record and as data`() {
        val message = "limited-log"
        val properties = mapOf("long" to "v".repeat(2000)) + (0 until 100).associate { "prop$it" to "value" }
        val seen = mutableListOf<Map<String, Any>>()
        var cut: Any? = null
        // the first processor overwrites an attribute Embrace cut, which the processors after it see
        val scrubbing = FakeLogRecordProcessor { log ->
            if (log.body?.toString() == message) {
                cut = log.attributes["long"]
                log.setStringAttribute("long", "scrubbed")
            }
        }
        val capturing = FakeLogRecordProcessor { log ->
            if (log.body?.toString() == message) {
                seen.add(log.attributes)
                seen.add(log.toLogRecordData().attributes)
            }
        }
        val java = FakeOtelJavaLogRecordProcessor { log ->
            val data = log.toLogRecordData()
            if (data.bodyValue?.asString() == message) {
                seen.add(data.attributes.asMap().entries.associate { it.key.key to it.value })
            }
        }

        testRule.runTest(
            sdkConfig = {
                otel {
                    addLogRecordProcessor(scrubbing)
                    addLogRecordProcessor(capturing)
                    addJavaLogRecordProcessor(java)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage(message, Severity.Info, properties)
                }
            },
            assertAction = {
                assertEquals("v".repeat(1021) + "...", cut)
                assertEquals(3, seen.size)
                seen.forEach { attributes ->
                    assertEquals(99, attributes.keys.count { it.startsWith("prop") })
                    assertEquals("scrubbed", attributes["long"])
                }
            }
        )
    }

    @Test
    fun `private telemetry is not passed to user-supplied processors or exporters`() {
        val spanProcessor = FakeSpanProcessor()
        val logProcessor = FakeLogRecordProcessor()
        val spanExporter = FakeSpanExporter()
        val logExporter = FakeLogRecordExporter()
        lateinit var errorHandler: ErrorHandler

        testRule.runTest(
            setupAction = {
                errorHandler = getFakeErrorHandler().apply { throwOnSdkError = false }
            },
            sdkConfig = {
                otel {
                    addSpanProcessor(spanProcessor)
                    addLogRecordProcessor(logProcessor)
                    addSpanExporter(spanExporter)
                    addLogRecordExporter(logExporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan("public-span").stop()
                    embrace.logMessage("public-log", Severity.Info)
                    errorHandler.trackSdkError(SdkErrorType.InternalInterfaceFail, RuntimeException("internal"))
                }
            },
            assertAction = {
                assertNotNull(getSingleLogEnvelope().getLogWithAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE, "internal"))
                assertNotNull(getSingleSessionEnvelope())

                assertEquals(listOf("public-log"), logProcessor.processedLogBodies)
                assertTrue(spanProcessor.endedSpanNames.containsAll(listOf("public-span", "emb-session")))
                assertFalse((spanProcessor.startedSpanNames + spanProcessor.endedSpanNames).contains("emb-sdk-init"))

                assertEquals(listOf("public-log"), logExporter.exportedLogs.map { it.body })
                val exportedSpanNames = spanExporter.exportedSpans.map { it.name }
                assertTrue(exportedSpanNames.containsAll(listOf("public-span", "emb-session")))
                assertFalse(exportedSpanNames.contains("emb-sdk-init"))
            }
        )
    }

    @Test
    fun `span exported to user-supplied SpanExporter using Java API`() {
        val exporter = FakeOtelJavaSpanExporter()
        val spanName = "test-java-exporter-span"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addJavaSpanExporter(exporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                exporter.awaitSpanExport(1)
                assertTrue(exporter.exportedSpans.any { it.name == spanName })
            }
        )
    }

    @Test
    fun `log record exported to user-supplied LogRecordExporter using Java API`() {
        val exporter = FakeOtelJavaLogRecordExporter()
        val logMessage = "test-java-exporter-log"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addJavaLogRecordExporter(exporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage(logMessage, Severity.Info)
                }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.body.asString() == logMessage }
                assertTrue(exporter.exportedLogs.any { it.body.asString() == logMessage })
            }
        )
    }

    @Test
    fun `span exported to user-supplied SpanProcessor using Java API`() {
        val processor = FakeOtelJavaSpanProcessor()
        val spanName = "test-java-processor-span"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addJavaSpanProcessor(processor)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                assertTrue(processor.startedSpanNames.contains(spanName))
                assertTrue(processor.endedSpanNames.contains(spanName))
            }
        )
    }

    @Test
    fun `log record exported to user-supplied LogRecordProcessor using Java API`() {
        val processor = FakeOtelJavaLogRecordProcessor()

        testRule.runTest(
            sdkConfig = {
                otel {
                    addJavaLogRecordProcessor(processor)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("test-java-processor-log", Severity.Info)
                }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.body.asString() == "test-java-processor-log" }
                assertTrue(processor.logCount > 0)
            }
        )
    }

    @Test
    fun `add opentelemetry-kotlin exporters`() {
        val logRecordExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        val spanName = "test"
        val logMessage = "Hello, World!"

        testRule.runTest(
            sdkConfig = {
                otel {
                    addLogRecordExporter(logRecordExporter)
                    addSpanExporter(spanExporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                    embrace.logMessage(logMessage, Severity.Info)
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                awaitLogs(1) { it.body.asString() == logMessage }
                spanExporter.exportedSpans.single { it.name == spanName }
                logRecordExporter.exportedLogs.single { it.body == logMessage }
            }
        )
    }

    @Test
    fun `test otel export without sending data to embrace`() {
        val logRecordExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        val spanName = "test"
        val logMessage = "Hello, World!"
        lateinit var errorHandler: FakeErrorHandler

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                project = FakeProjectConfig(appId = null)
            ),
            setupAction = {
                errorHandler = getFakeErrorHandler().apply { throwOnSdkError = false }
            },
            sdkConfig = {
                otel {
                    addLogRecordExporter(logRecordExporter)
                    addSpanExporter(spanExporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                    embrace.logMessage(logMessage, Severity.Info)
                    embrace.logException(IllegalStateException("handled"))
                }
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
                assertEquals(0, getLogEnvelopes(0).size)

                // without an app ID, SDK errors would reach no one, so none are recorded, including the missing resurrection's
                testRule.services.workerThreadPool.backgroundWorker(Worker.Background.IoRegWorker).submit {}
                    .get(WORKER_DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertEquals(emptyList<String>(), errorHandler.sdkErrorMessages.map { it.msg })
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                awaitLogs(1) { it.body.asString() == logMessage }
                awaitLogs(1) { it.attributes.toStringMap()[ExceptionAttributes.EXCEPTION_MESSAGE] == "handled" }

                assertTrue(spanExporter.exportedSpans.any { it.name == "emb-session" })
                assertEquals(2, logRecordExporter.exportedLogs.size)
                val exportedKeys = spanExporter.exportedSpans.flatMap { it.attributes.keys } +
                    logRecordExporter.exportedLogs.flatMap { it.attributes.keys }
                assertEquals(
                    emptyList<String>(),
                    exportedKeys.filter { it.startsWith("emb.private") || it.startsWith("emb.usage.") || it.startsWith("emb.storage.") },
                )
                assertEquals(spanExporter.exportedSpans.size, spanExporter.exportCount)
                assertEquals(logRecordExporter.exportedLogs.size, logRecordExporter.exportCount)
            }
        )
    }

    @Test
    fun `without an app ID no Embrace limit applies to logs or spans`() {
        val logRecordExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        val logAttributes = linkedMapOf<String, Any>("o".repeat(200) to "long-key", "long-value" to "w".repeat(2000), "unserializable" to Any())
        repeat(147) { logAttributes["key$it"] = "value" }
        val eventAttributes = mapOf("long-value" to "w".repeat(2000)) + (0 until 14).associate { "event-key$it" to "value" }
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                project = FakeProjectConfig(appId = null)
            ),
            sdkConfig = {
                otel {
                    addLogRecordExporter(logRecordExporter)
                    addSpanExporter(spanExporter)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage("m".repeat(129), Severity.Info, logAttributes)
                    val linked = checkNotNull(embrace.startSpan("linked")).apply { stop() }
                    checkNotNull(embrace.startSpan("n".repeat(129))).apply {
                        setAttribute("o".repeat(200), "long-key")
                        setAttribute("long-value", "w".repeat(2000))
                        repeat(99) { setAttribute("key$it", "value") }
                        addEvent("event", null, eventAttributes)
                        repeat(10) { addEvent("event$it") }
                        addLink(checkNotNull(linked.spanContext), mapOf("long-value" to "w".repeat(2000)))
                        repeat(10) { addLink(checkNotNull(linked.spanContext), mapOf("link" to "$it")) }
                        stop()
                    }
                }
            },
            assertAction = {
                val log = logRecordExporter.exportedLogs.single { it.body == "m".repeat(129) }
                val expectedLogAttributes = logAttributes + ("unserializable" to "not serializable")
                assertEquals(expectedLogAttributes, log.attributes.filterKeys { it in logAttributes })

                val span = spanExporter.exportedSpans.single { it.name == "n".repeat(129) }
                val spanAttributes = span.attributes.filterKeys { !it.startsWith("emb.") }
                assertEquals(101, spanAttributes.size)
                assertEquals("long-key", spanAttributes["o".repeat(200)])
                assertEquals("w".repeat(2000), spanAttributes["long-value"])
                assertEquals(listOf("event") + (0 until 10).map { "event$it" }, span.events.map { it.name })
                assertEquals(eventAttributes, span.events.first().attributes)
                val customLinks = span.links.filter { link -> link.attributes.keys.none { it.startsWith("emb.") } }
                assertEquals(11, customLinks.size)
                assertEquals(mapOf("long-value" to "w".repeat(2000)), customLinks.first().attributes)
            }
        )
    }

    @Test
    fun `service name added as resource attribute`() {
        val spanExporter = FakeSpanExporter()
        val packageName = "default-package-name"

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                project = FakeProjectConfig(packageName = packageName)
            ),
            sdkConfig = {
                otel {
                    addSpanExporter(spanExporter)
                }
            },
            testCaseAction = {
                recordSession { }
            },
            assertAction = {
                val span = spanExporter.exportedSpans.first()
                assertEquals(packageName, span.resource.attributes[ServiceAttributes.SERVICE_NAME])

            },
            otelExportAssertion = {
                awaitSpans(1) {
                    it.name == "emb-session" && it.resource.attributes.toStringMap()[ServiceAttributes.SERVICE_NAME] == packageName
                }
            }
        )
    }

    @Test
    fun `span processors are invoked in order they were added`() {
        val startCalls = mutableListOf<String>()
        val endCalls = mutableListOf<String>()
        val spanName = "test-order-span"
        val processor1 = FakeSpanProcessor(
            onStartAction = {
                if (it.name == spanName) {
                    startCalls.add("a")
                }
            },
            onEndAction = {
                if (it.name == spanName) {
                    endCalls.add("a")
                }
            }
        )
        val processor2 = FakeSpanProcessor(
            onStartAction = {
                if (it.name == spanName) {
                    startCalls.add("b")
                }
            },
            onEndAction = {
                if (it.name == spanName) {
                    endCalls.add("b")
                }
            }
        )
        val processor3 = FakeSpanProcessor(
            onStartAction = {
                if (it.name == spanName) {
                    startCalls.add("c")
                }
            },
            onEndAction = {
                if (it.name == spanName) {
                    endCalls.add("c")
                }
            }
        )

        testRule.runTest(
            sdkConfig = {
                otel {
                    addSpanProcessor(processor1)
                    addSpanProcessor(processor2)
                    addSpanProcessor(processor3)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                assertEquals(listOf("a", "b", "c"), startCalls)
                assertEquals(listOf("a", "b", "c"), endCalls)
            }
        )
    }


    @Test
    fun `log record processors are invoked in order they were added`() {
        val msg = "Hello, world!"
        val calls = mutableListOf<String>()
        val processor1 = FakeLogRecordProcessor(
            onEmitAction = {
                calls.add("a")
            }
        )
        val processor2 = FakeLogRecordProcessor(
            onEmitAction = {
                calls.add("b")
            }
        )
        val processor3 = FakeLogRecordProcessor(
            onEmitAction = {
                calls.add("c")
            }
        )
        testRule.runTest(
            sdkConfig = {
                otel {
                    addLogRecordProcessor(processor1)
                    addLogRecordProcessor(processor2)
                    addLogRecordProcessor(processor3)
                }
            },
            testCaseAction = {
                recordSession {
                    embrace.logMessage(msg)
                }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.body.asString() == msg }
                assertEquals(listOf("a", "b", "c"), calls)
            }
        )
    }

    @Test
    fun `deprecated OTel config called before start is applied`() {
        val spanExporter = FakeSpanExporter()
        val spanProcessor = FakeSpanProcessor()
        val logExporter = FakeLogRecordExporter()
        val logProcessor = FakeLogRecordProcessor()
        val javaSpanExporter = FakeOtelJavaSpanExporter()
        val spanName = "deprecated-config-span"
        val logMessage = "deprecated-config-log"

        testRule.runTest(
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(spanProcessor)
                embrace.addLogRecordExporter(logExporter)
                embrace.addLogRecordProcessor(logProcessor)
                embrace.addJavaSpanExporter(javaSpanExporter)
                embrace.setResourceAttribute("test", "foo")
            },
            testCaseAction = {
                recordSession {
                    embrace.startSpan(spanName).stop()
                    embrace.logMessage(logMessage, Severity.Info)
                }
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == spanName }
                awaitLogs(1) { it.body.asString() == logMessage }
                javaSpanExporter.awaitSpanExport(1)
                val span = spanExporter.exportedSpans.single { it.name == spanName }
                assertEquals("foo", span.resource.attributes["test"])
                assertTrue(spanProcessor.endedSpanNames.contains(spanName))
                assertTrue(logExporter.exportedLogs.any { it.body == logMessage })
                assertTrue(logProcessor.processedLogBodies.contains(logMessage))
                assertTrue(javaSpanExporter.exportedSpans.any { it.name == spanName })
            }
        )
    }

    @Test
    fun `deprecated OTel config called after start is ignored and logged`() {
        val spanExporter = FakeSpanExporter()
        val javaSpanExporter = FakeOtelJavaSpanExporter()
        lateinit var errorHandler: FakeErrorHandler

        testRule.runTest(
            setupAction = {
                errorHandler = getFakeErrorHandler()
            },
            testCaseAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addJavaSpanExporter(javaSpanExporter)
                recordSession {
                    embrace.startSpan("test").stop()
                }
            },
            assertAction = {
                assertNotNull(getSingleSessionEnvelope())
                assertTrue(spanExporter.exportedSpans.isEmpty())
                assertTrue(javaSpanExporter.exportedSpans.isEmpty())
                assertEquals(
                    List(2) { "OTel must be configured before Embrace.start() is called, cannot add_span_exporter." },
                    errorHandler.warningMessages.map { it.msg }.filter { it.startsWith("OTel must be configured") },
                )
            }
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val WORKER_DRAIN_TIMEOUT_SECONDS = 5L
    }
}
