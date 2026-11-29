package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateReplay
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import java.util.Collections

/**
 * A real recorder on a fake clock, with a helper to report state values like a data source would.
 */
internal class StateFixture(val clock: FakeClock = FakeClock()) {

    private var replayTarget: StateReplay? = null

    private val forwardingReplay = object : StateReplay {
        override fun onPartOpen(ticket: JournalTicket, startMs: Long, snapshot: StateSnapshot) {
            replayTarget?.onPartOpen(ticket, startMs, snapshot)
        }

        override fun onChange(
            ticket: JournalTicket,
            change: JournalRecord.Change,
            previous: StateValue?,
            snapshot: StateSnapshot,
        ): Boolean = replayTarget?.onChange(ticket, change, previous, snapshot) ?: true
    }

    val recorder = StateRecorder(clock, replay = forwardingReplay)

    /**
     * Sends what the recorder tells its replay on to [replay].
     */
    fun replayTo(replay: StateReplay) {
        replayTarget = replay
    }
    private val declarations = mutableMapOf<String, StateDeclaration>()

    fun set(
        name: String,
        value: String,
        system: Boolean = false,
        timeMs: Long = clock.now(),
        attributes: Map<String, String> = emptyMap(),
    ) {
        val declaration = declarations.getOrPut(name) {
            StateDeclaration.create(name, limit = 100, keys = listOf("reason")).also(recorder::onDeclaration)
        }
        recorder.onUpdate(StateUpdate(declaration, StateValue.of(value, system), timeMs, attributes))
    }
}

/**
 * The real OpenTelemetry pipeline on opentelemetry-kotlin's regular (pure Kotlin) implementation, with state recorded through
 * [state] and fakes standing in for app-supplied exporters and processors.
 */
internal class StatePipeline(
    val state: StateFixture,
    rendering: StateRendering?,
    appHasLogReceiver: Boolean = true,
    processIdentifier: String = "process-id",
    withSpanReceivers: Boolean = true,
) {
    val spanRepository = SpanRepository(FakeErrorHandler())
    val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
    val spanExporter = FakeSpanExporter()
    val logExporter = FakeLogRecordExporter()
    val emitThreads: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val logProcessor = FakeLogRecordProcessor { emitThreads.add(Thread.currentThread().name) }
    val startedSpanAttributes = mutableListOf<Map<String, Any>>()
    val endedSpanAttributes = mutableListOf<Map<String, Any>>()
    val spanProcessor = FakeSpanProcessor(
        onStartAction = { startedSpanAttributes.add(it.attributes.toMap()) },
        onEndAction = { endedSpanAttributes.add(it.attributes.toMap()) },
    )

    val config = OtelSdkConfig(
        spanRepository = spanRepository,
        logSink = logSink,
        sdkName = "sdk",
        sdkVersion = "1.0",
        appVersion = "2.5.1",
        packageName = "com.test.app",
        systemInfo = SystemInfo(),
        uuidSource = TestUuidSource(),
        processIdentifierProvider = { processIdentifier },
        externalExportDispatcher = immediateExportDispatcher(),
        stateExportProvider = { StateExportConfig(state.recorder, rendering, appHasLogReceiver) },
    ).also {
        if (withSpanReceivers) {
            it.externalConfig.addSpanExporter(spanExporter)
            it.externalConfig.addSpanProcessor(spanProcessor)
        }
        it.externalConfig.addLogExporter(logExporter)
        it.externalConfig.addLogRecordProcessor(logProcessor)
    }

    val sdk = OtelSdkWrapper(
        otelClock = FakeOtelKotlinClock(state.clock),
        configuration = config,
        spanServiceProvider = ::FakeSpanService,
        errorHandler = FakeErrorHandler(),
        useKotlinSdk = true,
    )
}
