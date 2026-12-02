package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.otel.java.addJavaSpanProcessor
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import io.opentelemetry.sdk.common.CompletableResultCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicReference

/**
 * What an app's own span processors see of state on the spans they are handed, and the SDK's stem on a span, which no app write
 * reaches.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateSpanProcessorWriteTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    private val appSpans = RecordingAppSpanExporter()

    @Test
    fun `reading a held verbose span after it stops gives the values it ended under`() {
        val kept = AtomicReference<ReadWriteSpan>()
        var whileRunning: Map<String, Any> = emptyMap()
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { stateRenderingSetting = "verbose" },
            preSdkStartAction = {
                embrace.addSpanProcessor(FakeSpanProcessor(onStartAction = { if (it.name == "kept") kept.set(it) }))
            },
            testCaseAction = {
                recordSession {
                    reportTest("before")
                    val span = embrace.startSpan("kept")
                    reportTest("after")
                    whileRunning = checkNotNull(kept.get()).attributes
                    clock.tick(10)
                    span.stop()
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertEquals("before", whileRunning[StateAttributeKeys.VALUE_PREFIX + TEST_STATE])
                assertFalse(whileRunning.keys.any { it.startsWith(StateAttributeKeys.END_VALUE_PREFIX) })

                val span = checkNotNull(kept.get())
                listOf(span.attributes, span.toSpanData().attributes).forEach { attributes ->
                    assertEquals("before", attributes[StateAttributeKeys.VALUE_PREFIX + TEST_STATE])
                    assertEquals("after", attributes[StateAttributeKeys.END_VALUE_PREFIX + TEST_STATE])
                    assertEquals(session.seqOfChange(TEST_STATE, "before"), attributes[StateAttributeKeys.SEQ])
                    assertEquals(session.seqOfChange(TEST_STATE, "after"), attributes[StateAttributeKeys.END_SEQ])
                }
                assertEquals(
                    listOf(StateAttributeKeys.SEQ, StateAttributeKeys.END_SEQ),
                    session.findSpanByName("kept").stateStemAttributeKeys(),
                )
            },
        )
    }

    @Test
    fun `stem keys never land on a span, whichever setter a processor uses or whichever SDK call adds them`() {
        val sdkRefusals = mutableListOf<Boolean>()
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = {
                embrace.addSpanProcessor(StemWritingSpanProcessor())
                embrace.addJavaSpanProcessor(StemWritingJavaSpanProcessor())
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    reportTest("current")
                    val span = embrace.startSpan("sdk-span")
                    sdkRefusals.add(span.addAttribute(StateAttributeKeys.STEM + "custom.sdk", "x"))
                    sdkRefusals.add(span.addAttribute(StateAttributeKeys.SEQ, "999"))
                    sdkRefusals.add(span.addAttribute("app.sdk", "kept"))
                    clock.tick(10)
                    span.stop()
                    embrace.recordCompletedSpan(
                        "recorded",
                        clock.now() - 5,
                        clock.now(),
                        attributes = mapOf(StateAttributeKeys.STEM + "custom.recorded" to "x", "app.recorded" to "kept"),
                    )
                    val otelSpan = embrace.getOpenTelemetryKotlin().getTracer("app-tracer").startSpan("otel-api")
                    otelSpan.setStringAttribute(StateAttributeKeys.STEM + "custom.otel", "x")
                    otelSpan.setStringAttribute("app.otel", "kept")
                    clock.tick(10)
                    otelSpan.end()
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertEquals(listOf(false, false, true), sdkRefusals)
                val seq = session.seqOfChange(TEST_STATE, "current")

                listOf("sdk-span", "recorded", "otel-api").forEach { name ->
                    session.assertOnlyLinkUnderStem(name, seq)
                    val exported = appSpans.awaitSpan(name)
                    assertEquals(name, listOf(StateAttributeKeys.SEQ), exported.attributes.keys.stateStemKeys())
                    assertEquals(name, seq, exported.attributes[StateAttributeKeys.SEQ])
                    PROCESSOR_KEPT_KEYS.forEach { key -> assertTrue("$name lacks $key", exported.attributes.containsKey(key)) }
                }
                assertEquals("kept", session.findSpanByName("sdk-span").attributes.payloadAttribute("app.sdk"))
                assertEquals("kept", session.findSpanByName("recorded").attributes.payloadAttribute("app.recorded"))
                assertEquals("kept", session.findSpanByName("otel-api").attributes.payloadAttribute("app.otel"))
            },
        )
    }

    private fun EmbraceActionInterface.reportTest(value: Any) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(10))
    }

    private fun Envelope<SessionPartPayload>.assertOnlyLinkUnderStem(name: String, seq: Long) {
        val span = findSpanByName(name)
        assertEquals(name, listOf(StateAttributeKeys.SEQ), span.stateStemAttributeKeys())
        assertEquals(name, seq.toString(), span.attributes.payloadAttribute(StateAttributeKeys.SEQ))
        assertNull(name, span.attributes.payloadAttribute(StateAttributeKeys.VALUE_PREFIX + TEST_STATE))
        PROCESSOR_KEPT_KEYS.forEach { key -> assertTrue("$name lacks $key", span.attributes.payloadAttribute(key) != null) }
    }

    /**
     * Writes under the stem with each setter a Kotlin span processor is handed, as a span starts and as it ends, beside one
     * write of its own that should stand.
     */
    private class StemWritingSpanProcessor : SpanProcessor {
        override fun isStartRequired(): Boolean = true
        override fun isOnEndingRequired(): Boolean = true
        override fun isEndRequired(): Boolean = false

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            span.writeUnderStem("start")
            span.setStringAttribute("app.processor.start", "kept")
        }

        override fun onEnding(span: ReadWriteSpan) {
            span.writeUnderStem("ending")
            span.setStringAttribute("app.processor.ending", "kept")
        }

        override fun onEnd(span: ReadableSpan) = Unit

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

        private fun ReadWriteSpan.writeUnderStem(phase: String) {
            val prefix = StateAttributeKeys.STEM + "custom.$phase."
            setBooleanAttribute(prefix + "boolean", true)
            setStringAttribute(prefix + "string", "x")
            setLongAttribute(prefix + "long", 1L)
            setDoubleAttribute(prefix + "double", 1.0)
            setBooleanListAttribute(prefix + "boolean-list", listOf(true))
            setStringListAttribute(prefix + "string-list", listOf("x"))
            setLongListAttribute(prefix + "long-list", listOf(1L))
            setDoubleListAttribute(prefix + "double-list", listOf(1.0))
            setByteArrayAttribute(prefix + "bytes", byteArrayOf(1))
            setAnyValueAttribute(prefix + "any", AnyValue.StringValue("x"))
            setLongAttribute(StateAttributeKeys.SEQ, 999L)
            setLongAttribute(StateAttributeKeys.END_SEQ, 999L)
            setStringAttribute(StateAttributeKeys.VALUE_PREFIX + TEST_STATE, "written-by-app")
        }
    }

    /**
     * The same through the Java span processor an app can add, with each way its span takes an attribute. Its types are written
     * in full since they share their simple names with the Kotlin ones.
     */
    private class StemWritingJavaSpanProcessor : io.opentelemetry.sdk.trace.SpanProcessor {
        override fun onStart(parentContext: io.opentelemetry.context.Context, span: io.opentelemetry.sdk.trace.ReadWriteSpan) {
            val prefix = StateAttributeKeys.STEM + "custom.java."
            span.setAttribute(prefix + "string", "x")
            span.setAttribute(prefix + "long", 1L)
            span.setAttribute(prefix + "double", 1.0)
            span.setAttribute(prefix + "boolean", true)
            span.setAttribute(AttributeKey.stringArrayKey(prefix + "string-list"), listOf("x"))
            span.setAllAttributes(Attributes.of(AttributeKey.stringKey(prefix + "all"), "x"))
            span.setAttribute(StateAttributeKeys.SEQ, 999L)
            span.setAttribute("app.java", "kept")
        }

        override fun isStartRequired(): Boolean = true

        override fun onEnd(span: io.opentelemetry.sdk.trace.ReadableSpan) = Unit

        override fun isEndRequired(): Boolean = false

        override fun forceFlush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private companion object {
        const val TEST_STATE = "test"
        val PROCESSOR_KEPT_KEYS = listOf("app.processor.start", "app.processor.ending", "app.java")
    }
}
