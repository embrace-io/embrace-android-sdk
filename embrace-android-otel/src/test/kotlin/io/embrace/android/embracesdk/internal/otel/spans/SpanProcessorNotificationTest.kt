package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.Tracer
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.export.compositeSpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Asserts the current behavior that [SpanProcessor] does not invoke span change listeners.
 */
@RunWith(Parameterized::class)
internal class SpanProcessorNotificationTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var fakeClock: FakeClock
    private lateinit var otelClock: FakeOtelKotlinClock
    private lateinit var otelInstance: OpenTelemetry
    private lateinit var tracer: Tracer
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanFactory: EmbraceSpanFactory
    private val observed = mutableListOf<EmbraceSdkSpan>()

    @Before
    fun setup() {
        fakeClock = FakeClock()
        otelClock = FakeOtelKotlinClock(fakeClock)
        spanExporter = FakeSpanExporter()
        otelInstance = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export {
                    compositeSpanProcessor(
                        EmbraceSpanProcessor(
                            sessionIdsProvider = {
                                FakeSessionIdsProvider(
                                    userSessionId = "user-session-id",
                                    sessionPartId = "session-part-id",
                                )
                            },
                            processIdentifier = "test-process",
                            spanExporter = spanExporter,
                        ),
                        HostSpanProcessor(),
                    )
                }
            },
        )
        tracer = otelInstance.getTracer("test-tracer")
        val telemetryService = FakeInternalTelemetryService()
        spanRepository = SpanRepository(FakeErrorHandler()).apply { addSpanChangeListener(observed::add) }
        spanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = telemetryService),
            telemetryService = telemetryService,
            errorHandler = FakeErrorHandler(),
        )
        fakeClock.tick(100)
    }

    @Test
    fun `attributes written by a span processor do not notify`() {
        val span = createSpan()
        observed.clear()

        span.start()
        assertEquals("start should be the only notification", listOf(span), observed)

        span.end()
        assertEquals("stop should add exactly one more", listOf(span, span), observed)
    }

    @Test
    fun `attributes written by a span processor are absent from the snapshot`() {
        val span = createSpan().apply { start() }
        val snapshot = checkNotNull(span.snapshot()).attributes.orEmpty()

        listOf(
            HOST_PROCESSOR_KEY,
            EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
            EmbSessionAttributes.EMB_SESSION_PART_ID,
            EmbSessionAttributes.EMB_USER_SESSION_ID,
        ).forEach { key ->
            assertNull("$key should not reach the snapshot", snapshot.findAttributeValue(key))
        }
    }

    @Test
    fun `attributes written by a span processor do reach the exported span`() {
        createSpan().apply {
            start()
            end()
        }

        val exported = spanExporter.exportedSpans.single { it.name == SPAN_NAME }.attributes
        assertEquals(HOST_PROCESSOR_VALUE, exported[HOST_PROCESSOR_KEY])
        assertEquals("test-process", exported[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
        assertEquals("session-part-id", exported[EmbSessionAttributes.EMB_SESSION_PART_ID])
        assertEquals("user-session-id", exported[EmbSessionAttributes.EMB_USER_SESSION_ID])
    }

    private fun createSpan(): EmbraceSdkSpan = spanFactory.create(
        otelSpanStartArgs = OtelSpanStartArgs(
            name = SPAN_NAME,
            type = EmbType.Performance.Default,
            internal = false,
            private = false,
            tracer = tracer,
            openTelemetry = otelInstance,
        ),
    )

    private class HostSpanProcessor : SpanProcessor {
        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            span.setStringAttribute(HOST_PROCESSOR_KEY, HOST_PROCESSOR_VALUE)
        }

        override fun onEnding(span: ReadWriteSpan) {}
        override fun onEnd(span: ReadableSpan) {}
        override fun isStartRequired() = true
        override fun isEndRequired() = false
        override fun isOnEndingRequired() = false
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        const val SPAN_NAME = "test-span"
        const val HOST_PROCESSOR_KEY = "host.processor.attribute"
        const val HOST_PROCESSOR_VALUE = "written-by-processor"
    }
}
