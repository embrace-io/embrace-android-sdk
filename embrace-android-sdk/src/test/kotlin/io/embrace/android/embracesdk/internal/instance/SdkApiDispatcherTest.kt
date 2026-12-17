package io.embrace.android.embracesdk.internal.instance

import android.app.Activity
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeEmbraceInternalInterface
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.NoopEmbraceInternalInterface
import io.embrace.android.embracesdk.internal.api.delegate.EmbraceLogDsl
import io.embrace.android.embracesdk.internal.network.EmbraceNetworkRequestDsl
import io.embrace.android.embracesdk.internal.network.parent.NoopNetworkSpanParentToken
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.logs.LogDsl
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkSpanParent
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.SpanStartDsl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

internal class SdkApiDispatcherTest {

    private val calls = mutableListOf<String>()
    private val startConfigs = mutableListOf<(SdkConfig.() -> Unit)?>()
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var sdk: SdkApiDispatcher
    private val otelConfig = ExternalOtelConfig()

    @Before
    fun setUp() {
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        sdk = SdkApiDispatcher(
            recordingSdkApi(calls),
            telemetryService,
            errorHandler,
            otelConfig,
            onStart = { _, config ->
                calls += "onStart"
                startConfigs += config
            },
            onDisable = { calls += "onDisable" },
        )
    }

    @Test
    fun `lifecycle calls do not reach the target`() {
        val config: SdkConfig.() -> Unit = {}
        sdk.start(Activity())
        sdk.start(Activity(), config)
        sdk.disable()
        assertEquals(listOf("onStart", "onStart", "onDisable"), calls)
        assertEquals(listOf(null, config), startConfigs)
    }

    @Test
    fun `lifecycle callback exceptions are reported`() {
        val dispatcher = SdkApiDispatcher(
            recordingSdkApi(calls),
            telemetryService,
            errorHandler,
            otelConfig,
            onStart = { _, _ -> error("start failed") },
            onDisable = { error("disable failed") },
        )
        dispatcher.start(Activity())
        dispatcher.disable()
        assertEquals(
            listOf("start failed", "disable failed"),
            errorHandler.sdkErrorMessages.map { it.throwable?.message },
        )
    }

    @Test
    fun `calls reach the target`() {
        sdk.logMessage("message")
        sdk.userIdentifier = "user"
        sdk.addUserSessionProperty("key", "value", PropertyScope.Permanent)
        assertEquals(listOf("logMessage/4", "setUserIdentifier/1", "addUserSessionProperty/3"), calls)
    }

    @Test
    fun `calls reach a replaced target`() {
        val replacementCalls = mutableListOf<String>()
        sdk.target = recordingSdkApi(replacementCalls)
        sdk.logMessage("message")
        assertEquals(emptyList<String>(), calls)
        assertEquals(listOf("logMessage/4"), replacementCalls)
    }

    @Test
    fun `members with default bodies are forwarded rather than expanded`() {
        sdk.trackExperiment("exp")
        sdk.untrackExperiment("exp")
        sdk.trackFeatureFlag("flag")
        sdk.untrackFeatureFlag("flag")
        assertEquals(
            listOf(
                "trackExperiment/3",
                "untrackExperiment/2",
                "trackFeatureFlag/3",
                "untrackFeatureFlag/2",
            ),
            calls,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `logException does not read the throwable message outside the guard`() {
        val throwable = object : RuntimeException() {
            override val message: String get() = error("hostile getMessage")
        }
        sdk.logException(throwable)
        assertEquals(listOf("logException/4"), calls)
        assertEquals(listOf("log_message"), telemetryService.apiCalls)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated child span overloads reach the target through the action overload`() {
        val activity = Activity()
        sdk.addLoadTraceChildSpan(activity, "span", 1, 2)
        sdk.addLoadTraceChildSpan(activity, "span", 1, 2, mapOf("key" to "value"), emptyList(), null)
        sdk.addStartupTraceChildSpan("span", 1, 2)
        sdk.addStartupTraceChildSpan("span", 1, 2, mapOf("key" to "value"), emptyList(), null)
        assertEquals(
            listOf(
                "addLoadTraceChildSpan/6",
                "addLoadTraceChildSpan/6",
                "addStartupTraceChildSpan/5",
                "addStartupTraceChildSpan/5",
            ),
            calls,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deprecated otel config is applied until start`() {
        val spanExporter = FakeSpanExporter()
        val spanProcessor = FakeSpanProcessor()
        val logExporter = FakeLogRecordExporter()
        val logProcessor = FakeLogRecordProcessor()
        sdk.addSpanExporter(spanExporter)
        sdk.addSpanProcessor(spanProcessor)
        sdk.addLogRecordExporter(logExporter)
        sdk.addLogRecordProcessor(logProcessor)
        sdk.setResourceAttribute("key", "value")

        sdk.start(Activity())
        sdk.addSpanExporter(FakeSpanExporter())
        sdk.setResourceAttribute("key", "late")

        assertEquals(listOf(spanExporter), otelConfig.getSpanExporters())
        assertEquals(listOf(spanProcessor), otelConfig.getSpanProcessors())
        assertEquals(listOf(logExporter), otelConfig.getLogExporters())
        assertEquals(listOf(logProcessor), otelConfig.getLogRecordProcessors())
        assertEquals(mapOf("key" to "value"), otelConfig.getResourceAttributes())
        assertEquals(
            listOf(
                "OTel must be configured before Embrace.start() is called, cannot add_span_exporter.",
                "OTel must be configured before Embrace.start() is called, cannot set_resource_attribute.",
            ),
            errorHandler.warningMessages.map { it.msg },
        )
        assertEquals(listOf("onStart"), calls)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `public api usage is recorded`() {
        sdk.logMessage("message")
        sdk.logMessage("message") { setException(RuntimeException()) }
        sdk.userIdentifier = "user"
        sdk.endUserSession()
        sdk.trackExperiment("exp")
        sdk.trackExperiments(emptyList())
        sdk.untrackFeatureFlags(emptyList())
        sdk.deviceId
        sdk.applicationInitEnd()
        sdk.setNetworkSpanParent(invalidEmbraceSpanContext)
        sdk.clearNetworkSpanParent(NoopNetworkSpanParentToken)
        sdk.setNetworkSpanParentProvider { NetworkSpanParent.UseDefault }
        sdk.lastRunEndState
        sdk.applicationInitStart()
        sdk.createSpan("span")
        sdk.startSpan("span")
        sdk.recordSpan("span") {}
        sdk.recordCompletedSpan("span", 1, 2)
        sdk.getSpan("id")
        sdk.createExperiment("exp")
        sdk.createFeatureFlag("flag")
        sdk.getOpenTelemetry()
        sdk.addSpanExporter(FakeSpanExporter())
        sdk.addSpanProcessor(FakeSpanProcessor())
        sdk.addLogRecordExporter(FakeLogRecordExporter())
        sdk.addLogRecordProcessor(FakeLogRecordProcessor())
        sdk.setResourceAttribute("key", "value")
        assertEquals(
            listOf(
                "log_message",
                "log_message",
                "set_user_identifier",
                "end_session",
                "track_experiment",
                "track_experiment",
                "untrack_feature_flag",
                "get_device_id",
                "application_init_end",
                "set_network_span_parent",
                "clear_network_span_parent",
                "set_network_span_parent_provider",
                "get_last_run_end_state",
                "application_init_start",
                "create_span",
                "start_span",
                "record_span",
                "record_completed_span",
                "get_span",
                "create_experiment",
                "create_feature_flag",
                "get_opentelemetry",
                "add_span_exporter",
                "add_span_processor",
                "add_log_record_exporter",
                "add_log_record_processor",
                "set_resource_attribute",
            ),
            telemetryService.apiCalls,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `untracked apis do not record usage`() {
        sdk.start(Activity())
        sdk.isStarted
        sdk.getSdkCurrentTimeMs()
        sdk.disable()
        assertEquals(emptyList<String>(), telemetryService.apiCalls)
    }

    @Test
    fun `sdk exceptions are reported and a fallback is returned`() {
        sdk.target = throwingSdkApi()
        sdk.logMessage("message")
        assertFalse(sdk.startView("view"))
        assertSame(NoopEmbraceSdkSpan, sdk.startSpan("span"))
        assertEquals("", sdk.deviceId)
        assertSame(NoopNetworkSpanParentToken, sdk.setNetworkSpanParent(invalidEmbraceSpanContext))
        assertEquals(5, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `internal interface follows the target`() {
        assertSame(sdk.target.internalInterface, EmbraceInternalApi.delegate)
        val replacement = object : SdkInstance by recordingSdkApi(mutableListOf()) {
            override val internalInterface = FakeEmbraceInternalInterface()
        }
        sdk.target = replacement
        assertSame(replacement.internalInterface, EmbraceInternalApi.delegate)
    }

    @Test
    fun `user code runs when recordSpan throws before invoking it`() {
        sdk.target = throwingSdkApi()
        assertEquals("result", sdk.recordSpan("span") { "result" })
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `user code does not run twice when recordSpan throws after invoking it`() {
        var invocations = 0
        sdk.target = RecordSpanSdkApi { code -> code().also { error("sdk failure") } }
        val result = sdk.recordSpan("span") {
            invocations++
            "result"
        }
        assertEquals("result", result)
        assertEquals(1, invocations)
        assertEquals("sdk failure", errorHandler.sdkErrorMessages.single().throwable?.message)
    }

    @Test
    fun `user code exceptions propagate from recordSpan`() {
        sdk.target = RecordSpanSdkApi { code -> code() }
        val exc = IllegalArgumentException("user failure")
        assertSame(exc, assertThrows(IllegalArgumentException::class.java) { sdk.recordSpan("span") { throw exc } })
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `log DSL exceptions are user code errors and the log is still recorded`() {
        val target = DslSdkApi()
        sdk.target = target
        sdk.logMessage("x") { throw IllegalStateException("user failure") }
        assertUserCodeFailure()
        assertEquals(1, target.recordedCalls)
    }

    @Test
    fun `network DSL exceptions are user code errors and the request is still recorded`() {
        val target = DslSdkApi()
        sdk.target = target
        sdk.recordNetworkRequest("https://example.com", HttpMethod.Get, 1, 2) {
            completed(200) { throw IllegalStateException("user failure") }
        }
        assertUserCodeFailure()
        assertEquals(1, target.recordedCalls)
    }

    private fun assertUserCodeFailure() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
        assertEquals("user failure", errorHandler.warningMessages.single().throwable?.message)
    }

    private class DslSdkApi : SdkInstance by throwingSdkApi() {
        var recordedCalls = 0

        override fun logMessage(
            message: String,
            severity: Severity,
            attributes: Map<String, Any>,
            action: (LogDsl.() -> Unit)?,
        ) {
            action?.let { EmbraceLogDsl().apply(it) }
            recordedCalls++
        }

        override fun recordNetworkRequest(
            url: String,
            httpMethod: HttpMethod,
            startTimeMs: Long,
            endTimeMs: Long,
            action: NetworkRequestDsl.() -> Unit,
        ) {
            EmbraceNetworkRequestDsl(url, httpMethod, startTimeMs, endTimeMs).apply(action)
            recordedCalls++
        }
    }

    private class RecordSpanSdkApi(
        private val impl: (() -> Any?) -> Any?,
    ) : SdkInstance by throwingSdkApi() {
        @Suppress("UNCHECKED_CAST")
        override fun <T> recordSpan(
            name: String,
            parent: io.embrace.android.embracesdk.context.SpanContext?,
            autoTerminationMode: AutoTerminationMode,
            configure: (SpanStartDsl.() -> Unit)?,
            code: (EmbraceSpan) -> T,
        ): T = impl { code(NoopEmbraceSdkSpan) } as T
    }
}

private fun throwingSdkApi(): SdkInstance = Proxy.newProxyInstance(
    SdkInstance::class.java.classLoader,
    arrayOf(SdkInstance::class.java),
) { _, method, _ ->
    if (method.name == "getInternalInterface") NoopEmbraceInternalInterface else throw IllegalStateException(method.name)
} as SdkInstance

/**
 * An [SdkInstance] that records each call as `name/argumentCount`, so that overloads are told apart. Its internal
 * interface is [NoopEmbraceInternalInterface], and reading it isn't recorded.
 */
internal fun recordingSdkApi(calls: MutableList<String>, prefix: String = ""): SdkInstance = Proxy.newProxyInstance(
    SdkInstance::class.java.classLoader,
    arrayOf(SdkInstance::class.java),
) { _, method, _ ->
    if (method.name == "getInternalInterface") {
        return@newProxyInstance NoopEmbraceInternalInterface
    }
    calls += "$prefix${method.name}/${method.parameterCount}"
    if (method.returnType == Boolean::class.javaPrimitiveType) false else null
} as SdkInstance
