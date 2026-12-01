package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeReadWriteSpan
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.AppStateReader
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateDecoratingSpanProcessorTest {

    private val start = StateSnapshot.of(1, listOf("network"), listOf("wifi"), listOf(false))

    private val reader = object : AppStateReader {
        override fun current(): StateSnapshot = start
        override fun snapshotAt(timeMs: Long): StateSnapshot = start
    }

    @Test
    fun `releasing a discarded span's stored values does not blank the wrapper an app processor retained`() {
        val capture = OtelStateCapture(reader, appReceivesLogs = false, verboseSpans = true)
        val keeper = Keeper()
        val span = FakeReadWriteSpan()
        val context = fakeOpenTelemetry(OtelSdkMode.REGULAR).context.root().set(StateContextKeys.SPAN_START, start)

        StateDecoratingSpanProcessor(keeper, capture).onStart(span, context)
        // the span is discarded: the SDK drops its own hold on the values
        capture.releaseVerboseValues(span.spanContext.spanId)

        val kept = checkNotNull(keeper.kept)
        assertEquals("wifi", kept.attributes[AppStateKeys.VALUE + "network"])
        kept.setStringAttribute(AppStateKeys.SEQ, "999")
        assertNull(span.attributes[AppStateKeys.SEQ])
    }

    private class Keeper : SpanProcessor {
        var kept: ReadWriteSpan? = null

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            kept = span
        }

        override fun onEnding(span: ReadWriteSpan) {
        }

        override fun onEnd(span: ReadableSpan) {
        }

        override fun isStartRequired(): Boolean = true

        override fun isEndRequired(): Boolean = true

        override fun isOnEndingRequired(): Boolean = true

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }
}
