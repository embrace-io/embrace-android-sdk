package io.embrace.android.embracesdk.internal.instrumentation.startup

import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.utils.concurrent.OneShot
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import java.util.concurrent.atomic.AtomicReference

internal class StartupServiceImpl(
    private val destination: TelemetryDestination,
    private val errorHandler: ErrorHandler,
    appVersionStartupCounterProvider: () -> Int?,
) : StartupService {

    private val startupCounter: Int? by lazy { appVersionStartupCounterProvider()?.takeIf { it > 0 } }

    @Volatile
    private var sdkInitStartMs: Long? = null

    @Volatile
    private var sdkInitEndMs: Long? = null

    @Volatile
    private var threadName: String = "unknown"

    /**
     * SDK startup time. Only set for cold start sessions.
     */
    @Volatile
    private var sdkStartupDurationMs: Long? = null

    @Volatile
    private var endedInForeground: Boolean = false

    @Volatile
    private var attributesProvider: (() -> Map<String, Any>)? = null

    @Volatile
    private var sdkInitSessionIds: SessionIdsSnapshot? = null

    /**
     * The built attributes, memoized on first use so the provider is only ever invoked once
     * and every consumer attaches an identical set.
     */
    private val sdkInitAttributes = AtomicReference<Map<String, Any>?>(null)

    private val recordSdkInitSpanOnce = OneShot()

    override fun setSdkStartupInfo(
        startTimeMs: Long,
        endTimeMs: Long,
        endState: ProcessState,
        threadName: String,
        sessionIds: SessionIdsSnapshot?,
        attributesProvider: (() -> Map<String, Any>)?,
    ) {
        sdkInitStartMs = startTimeMs
        sdkInitEndMs = endTimeMs
        this.threadName = threadName
        endedInForeground = endState == ProcessState.Foreground
        sdkStartupDurationMs = endTimeMs - startTimeMs
        this.attributesProvider = attributesProvider
        sdkInitSessionIds = sessionIds
        sdkInitAttributes.set(null)
    }

    override fun recordSdkInitSpan() {
        val startTimeMs = sdkInitStartMs ?: return
        val endTimeMs = sdkInitEndMs ?: return
        recordSdkInitSpanOnce {
            val attributes = buildMap {
                put("ended-in-foreground", endedInForeground)
                put("thread-name", threadName)
                startupCounter?.let { counter ->
                    put(EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER, counter)
                }
                putAll(getSdkInitAttributes())
            }
            destination.recordCompletedSpan(
                name = "sdk-init",
                startTimeMs = startTimeMs,
                endTimeMs = endTimeMs,
                private = true,
                attributes = attributes,
                sessionIds = sdkInitSessionIds,
            )
        }
    }

    override fun getSdkStartupDuration(): Long? = sdkStartupDurationMs
    override fun getSdkInitStartMs(): Long? = sdkInitStartMs
    override fun getSdkInitEndMs(): Long? = sdkInitEndMs
    override fun getInitThreadName(): String = threadName
    override fun getAppVersionStartupCounter(): Int? = startupCounter
    override fun getSdkInitAttributes(): Map<String, Any> {
        sdkInitAttributes.get()?.let { return it }
        val computed = errorHandler.guardSdkCode(SdkErrorType.SdkInitAttributeCaptureFail, emptyMap()) {
            attributesProvider?.invoke() ?: emptyMap()
        }
        sdkInitAttributes.compareAndSet(null, computed)
        return sdkInitAttributes.get() ?: computed
    }
}
