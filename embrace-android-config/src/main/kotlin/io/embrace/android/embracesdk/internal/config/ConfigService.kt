package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.internal.config.behavior.NetworkBehavior
import io.embrace.android.embracesdk.internal.config.behavior.NetworkSpanForwardingBehavior
import io.embrace.android.embracesdk.internal.config.behavior.OtelBehavior
import io.embrace.android.embracesdk.internal.config.behavior.TraceparentInjectionBehavior
import io.embrace.android.embracesdk.internal.config.behavior.UserSessionBehavior
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.payload.AppFramework

/**
 * Provides access to the configuration for the customer's app.
 *
 * Configuration is configured for the user's app, and exposed via the API.
 */
interface ConfigService {

    /**
     * The resolved config.
     */
    val config: EmbraceConfig

    /**
     * How sessions should behave.
     */
    val sessionBehavior: UserSessionBehavior

    /**
     * How network call capture should behave.
     */
    val networkBehavior: NetworkBehavior

    /**
     * How the traceparent injection feature should behave
     */
    val traceparentInjectionBehavior: TraceparentInjectionBehavior

    /**
     * How the network span forwarding feature should behave
     */
    val networkSpanForwardingBehavior: NetworkSpanForwardingBehavior

    /**
     * Provides behavior for OpenTelemetry configuration
     */
    val otelBehavior: OtelBehavior

    /**
     * Codes of pct flags that are mid-rollout and enabled for this device.
     */
    val enabledPctRollouts: List<String>

    /**
     * Whether the second version of state capture runs in this process. It is decided once, as the SDK starts, and is true only
     * where its own switch selects the device and the first version's switch, multi-file persistence and the Kotlin
     * OpenTelemetry implementation are all on.
     */
    val stateCaptureV2Enabled: Boolean

    /**
     * The rendering of state the app set in its config file, as written there, or null when it set none.
     */
    val stateRenderingSetting: String?

    /**
     * The app framework that is currently in use.
     */
    val appFramework: AppFramework

    /**
     * The Embrace app ID. This is used to identify the app within the database.
     */
    val appId: String?

    /**
     * Whether only OTel exporters should be used. If this returns true,
     * the SDK should avoid enabling unnecessary systems (such as anything that creates requests
     * to Embrace).
     */
    fun isOnlyUsingOtelExporters(): Boolean

    /**
     * Provides build-related metadata for the app.
     */
    val buildInfo: BuildInfo

    /**
     * Unique identifier for this device that is persisted per-install.
     */
    val deviceId: String

    /**
     * The current native symbols.
     */
    val nativeSymbolMap: Map<String, String>?

    /**
     * Schedules requests for remote config. Called once, as early as possible, so the SDK can't get in a
     * permanently disabled state.
     */
    fun scheduleConfigRequests()
}
