package io.embrace.android.embracesdk.internal.arch.schema

import io.embrace.android.embracesdk.internal.logging.SdkErrorSnapshot
import io.embrace.android.embracesdk.semconv.EmbAeiAttributes
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbBreadcrumbAttributes
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbFocalMomentAttributes
import io.embrace.android.embracesdk.semconv.EmbInteractionResponsivenessAttributes
import io.embrace.android.embracesdk.semconv.EmbNetworkCapturedRequestAttributes
import io.embrace.android.embracesdk.semconv.EmbNetworkStateAttributes
import io.embrace.android.embracesdk.semconv.EmbNetworkStatusAttributes
import io.embrace.android.embracesdk.semconv.EmbPowerStateAttributes
import io.embrace.android.embracesdk.semconv.EmbPushNotificationAttributes
import io.embrace.android.embracesdk.semconv.EmbScreenLoadAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSmoothnessAttributes
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import io.embrace.android.embracesdk.semconv.EmbTapAttributes
import io.embrace.android.embracesdk.semconv.EmbThermalStateAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.HttpAttributes
import io.opentelemetry.kotlin.semconv.UrlAttributes

/**
 * The collections of attribute schemas used by the associated telemetry types.
 *
 * Each schema contains an [io.embrace.android.embracesdk.internal.arch.schema.EmbType]
 * that it is being applied to, as well as an optional [fixedObjectName] used for the recorded
 * telemetry data object if the same, fixed name is used for every instance.
 */

sealed class SchemaType(
    val telemetryType: EmbType,
    val fixedObjectName: String = "",
) {
    protected abstract val schemaAttributes: Map<String, Any>

    /**
     * The attributes defined for this schema that should be used to populate telemetry objects
     */
    fun attributes(): Map<String, Any> {
        val sendMode = telemetryType.sendMode
        return if (sendMode == SendMode.Default) {
            schemaAttributes
        } else {
            schemaAttributes.plus(EmbSessionAttributes.EMB_PRIVATE_SEND_MODE to sendMode.value)
        }
    }

    class Breadcrumb(message: String) : SchemaType(
        telemetryType = EmbType.System.Breadcrumb,
        fixedObjectName = "breadcrumb",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(EmbBreadcrumbAttributes.MESSAGE to message)
    }

    class View(
        viewName: String,
        isManual: Boolean = false,
    ) : SchemaType(
        telemetryType = EmbType.Ux.View,
        fixedObjectName = "screen-view",
    ) {
        override val schemaAttributes: Map<String, Any> = mutableMapOf<String, Any>(
            EmbViewAttributes.VIEW_NAME to viewName,
        ).apply {
            if (isManual) {
                put(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION, true)
            }
        }
    }

    /**
     * Represents a push notification event.
     * @param type The type of tap event. "tap"/"long_press". "tap" is the default.
     */
    class PushNotification(
        title: String?,
        type: String?,
        body: String?,
        id: String,
        from: String?,
        priority: Int,
    ) : SchemaType(
        telemetryType = EmbType.System.PushNotification,
        fixedObjectName = "push-notification",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            EmbPushNotificationAttributes.NOTIFICATION_TITLE to title,
            EmbPushNotificationAttributes.NOTIFICATION_TYPE to type,
            EmbPushNotificationAttributes.NOTIFICATION_BODY to body,
            EmbPushNotificationAttributes.NOTIFICATION_ID to id,
            EmbPushNotificationAttributes.NOTIFICATION_FROM to from,
            EmbPushNotificationAttributes.NOTIFICATION_PRIORITY to priority.toString(),
        ).toNonNullMap()
    }

    /**
     * Represents a tap breadcrumb event.
     * @param viewName The name of the view that the tap event occurred in.
     * @param type The type of tap event. "tap"/"long_press". "tap" is the default.
     * @param coords The coordinates of the tap event.
     */
    class Tap(
        viewName: String?,
        type: String = "tap",
        coords: String,
    ) : SchemaType(
        telemetryType = EmbType.Ux.Tap,
        fixedObjectName = "ui-tap",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            EmbViewAttributes.VIEW_NAME to viewName,
            EmbTapAttributes.TAP_TYPE to type,
            EmbTapAttributes.TAP_COORDS to coords,
        ).toNonNullMap()
    }

    class WebViewUrl(
        url: String,
    ) : SchemaType(
        telemetryType = EmbType.Ux.WebView,
        fixedObjectName = "web-view",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            UrlAttributes.URL_FULL to url,
        ).toNonNullMap()
    }

    class AeiLog(
        sessionPartId: String?,
        sessionIdError: String?,
        importance: Int?,
        pss: Long?,
        reason: Int?,
        rss: Long?,
        status: Int?,
        timestamp: Long?,
        description: String?,
        traceStatus: String?,
        crashNumber: Int?,
        aeiNumber: Int?,
        userSessionId: String?,
    ) : SchemaType(EmbType.System.Exit) {
        override val schemaAttributes: Map<String, String> = mapOf(
            EmbAeiAttributes.AEI_SESSION_PART_ID to sessionPartId,
            EmbAeiAttributes.AEI_USER_SESSION_ID to userSessionId,
            // keep session IDs empty as AEI is recorded in a different process
            EmbSessionAttributes.EMB_SESSION_PART_ID to "",
            EmbSessionAttributes.EMB_USER_SESSION_ID to "",
            EmbAeiAttributes.SESSION_ID_ERROR to sessionIdError,
            EmbAeiAttributes.PROCESS_IMPORTANCE to importance.toString(),
            EmbAeiAttributes.PSS to pss.toString(),
            EmbAeiAttributes.REASON to reason.toString(),
            EmbAeiAttributes.RSS to rss.toString(),
            EmbAeiAttributes.EXIT_STATUS to status.toString(),
            EmbAeiAttributes.TIMESTAMP to timestamp.toString(),
            EmbAeiAttributes.DESCRIPTION to description,
            EmbAeiAttributes.TRACE_STATUS to traceStatus,
            EmbAndroidAttributes.EMB_ANDROID_CRASH_NUMBER to crashNumber.toString(),
            EmbAndroidAttributes.EMB_ANDROID_AEI_CRASH_NUMBER to aeiNumber.toString(),
        ).toNonNullMap()
    }

    class NetworkRequest(networkRequestAttrs: Map<String, Any>) : SchemaType(EmbType.Performance.Network) {
        // Network request models live in modules this one can't depend on, so pass a map of attributes directly.
        override val schemaAttributes: Map<String, Any> = networkRequestAttrs
    }

    class Log(attributes: TelemetryAttributes) : SchemaType(EmbType.System.Log) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }

    class Exception(attributes: TelemetryAttributes) :
        SchemaType(EmbType.System.Exception) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }

    class JvmCrash(attributes: TelemetryAttributes) : SchemaType(EmbType.System.Crash) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }

    class ReactNativeCrash(attributes: TelemetryAttributes) : SchemaType(EmbType.System.ReactNativeCrash) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }

    class NativeCrash(attributes: TelemetryAttributes) : SchemaType(EmbType.System.NativeCrash) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }

    object LowPower : SchemaType(
        telemetryType = EmbType.System.LowPower,
        fixedObjectName = "device-low-power",
    ) {
        override val schemaAttributes: Map<String, String> = emptyMap()
    }

    class NetworkCapturedRequest(
        duration: Long?,
        endTime: Long?,
        httpMethod: String?,
        matchedUrl: String?,
        networkId: String,
        requestBody: String?,
        requestBodySize: Int?,
        requestQuery: String?,
        requestQueryHeaders: Map<String, String>?,
        requestSize: Int?,
        responseBody: String?,
        responseBodySize: Int?,
        responseHeaders: Map<String, String>?,
        responseSize: Int?,
        responseStatus: Int?,
        startTime: Long?,
        url: String?,
        errorMessage: String?,
        encryptedPayload: String?,
    ) : SchemaType(
        telemetryType = EmbType.System.NetworkCapturedRequest,
    ) {
        override val schemaAttributes: Map<String, Any> = mapOf(
            EmbNetworkCapturedRequestAttributes.DURATION to duration.toString(),
            EmbNetworkCapturedRequestAttributes.END_TIME to endTime.toString(),
            HttpAttributes.HTTP_REQUEST_METHOD to httpMethod,
            UrlAttributes.URL_FULL to matchedUrl,
            EmbNetworkCapturedRequestAttributes.NETWORK_ID to networkId,
            EmbNetworkCapturedRequestAttributes.REQUEST_BODY to requestBody,
            HttpAttributes.HTTP_REQUEST_BODY_SIZE to requestBodySize,
            EmbNetworkCapturedRequestAttributes.REQUEST_QUERY to requestQuery,
            HttpAttributes.HTTP_REQUEST_HEADER to requestQueryHeaders.toString(),
            EmbNetworkCapturedRequestAttributes.REQUEST_SIZE to requestSize.toString(),
            EmbNetworkCapturedRequestAttributes.RESPONSE_BODY to responseBody,
            HttpAttributes.HTTP_RESPONSE_BODY_SIZE to responseBodySize,
            HttpAttributes.HTTP_RESPONSE_HEADER to responseHeaders.toString(),
            EmbNetworkCapturedRequestAttributes.RESPONSE_SIZE to responseSize.toString(),
            HttpAttributes.HTTP_RESPONSE_STATUS_CODE to responseStatus,
            EmbNetworkCapturedRequestAttributes.START_TIME to startTime.toString(),
            EmbNetworkCapturedRequestAttributes.URL to url,
            ExceptionAttributes.EXCEPTION_MESSAGE to errorMessage,
            EmbNetworkCapturedRequestAttributes.ENCRYPTED_PAYLOAD to encryptedPayload,
        ).toNonNullMap()
    }

    class NetworkStatus(
        networkStatus: String,
    ) : SchemaType(
        telemetryType = EmbType.System.NetworkStatus,
        fixedObjectName = "network-status",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            EmbNetworkStatusAttributes.NETWORK to networkStatus,
        ).toNonNullMap()
    }

    class ThermalState(
        status: Int,
    ) : SchemaType(
        telemetryType = EmbType.Performance.ThermalState,
        fixedObjectName = "thermal-state",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            EmbThermalStateAttributes.STATUS to status.toString(),
        )
    }

    /**
     * Experimental smoothness vital: framerate quality over a single focal moment. Recorded as a
     * private span whose start/end bound the focal moment; the attributes carry the raw measures.
     */
    class Smoothness(
        outcome: String,
        frameCount: Int,
        normalizedDroppedFrames: Double,
        idleThresholdMs: Long,
        heldIdleThresholdMs: Long,
        jankHeuristicMultiplier: Double,
        // 0 when there was none, which leaves the attribute off
        worstGroupDroppedFrames: Int,
        longestStuckMs: Int,
    ) : SchemaType(
        telemetryType = EmbType.Performance.Smoothness,
        fixedObjectName = "smoothness",
    ) {
        override val schemaAttributes: Map<String, Any> = mapOf(
            EmbSmoothnessAttributes.SMOOTHNESS_OUTCOME to outcome,
            EmbSmoothnessAttributes.SMOOTHNESS_FRAME_COUNT to frameCount,
            EmbSmoothnessAttributes.SMOOTHNESS_NORMALIZED_DROPPED_FRAMES to normalizedDroppedFrames,
            EmbSmoothnessAttributes.SMOOTHNESS_IDLE_THRESHOLD_MS to idleThresholdMs,
            EmbSmoothnessAttributes.SMOOTHNESS_HELD_IDLE_THRESHOLD_MS to heldIdleThresholdMs,
            EmbSmoothnessAttributes.SMOOTHNESS_JANK_HEURISTIC_MULTIPLIER to jankHeuristicMultiplier,
            EmbSmoothnessAttributes.SMOOTHNESS_WORST_WINDOW_DROPPED_FRAMES to worstGroupDroppedFrames.takeIf { it > 0 },
            EmbSmoothnessAttributes.SMOOTHNESS_LONGEST_STUCK_MS to longestStuckMs.takeIf { it > 0 },
        ).toNonNullMap()
    }

    /**
     * Experimental screen-load vital: the time from a user's initial interaction until the destination
     * screen settles. Recorded as a private span whose start/end bound the load.
     */
    class ScreenLoad(
        screenName: String,
        outcome: String,
        navStartDelayMs: Long,
        navDurationMs: Long,
        firstFrameDurationMs: Long,
        idleThresholdMs: Long,
        timeoutMs: Long,
        navTimeoutMs: Long,
    ) : SchemaType(
        telemetryType = EmbType.Performance.ScreenLoad,
        fixedObjectName = "screen-load",
    ) {
        override val schemaAttributes: Map<String, Any> = mapOf(
            EmbViewAttributes.VIEW_NAME to screenName,
            EmbScreenLoadAttributes.SCREEN_LOAD_OUTCOME to outcome,
            EmbScreenLoadAttributes.SCREEN_LOAD_NAV_START_DELAY_MS to navStartDelayMs,
            EmbScreenLoadAttributes.SCREEN_LOAD_NAV_DURATION_MS to navDurationMs,
            EmbScreenLoadAttributes.SCREEN_LOAD_FIRST_FRAME_DURATION_MS to firstFrameDurationMs,
            EmbScreenLoadAttributes.SCREEN_LOAD_IDLE_THRESHOLD_MS to idleThresholdMs,
            EmbScreenLoadAttributes.SCREEN_LOAD_TIMEOUT_MS to timeoutMs,
            EmbScreenLoadAttributes.SCREEN_LOAD_NAV_TIMEOUT_MS to navTimeoutMs,
        )
    }

    /**
     * Experimental interaction responsiveness vital: touch-down dispatch delay and main-thread blocks over a focal moment.
     */
    class InteractionResponsiveness(
        outcome: String,
        dispatchDelayMs: Long?,
        longestBlockMs: Long,
        totalBlockedMs: Long,
        blockCount: Int,
        blockThresholdMs: Long,
        probeIntervalMs: Long,
    ) : SchemaType(
        telemetryType = EmbType.Performance.InteractionResponsiveness,
        fixedObjectName = "interaction-responsiveness",
    ) {
        override val schemaAttributes: Map<String, Any> = mapOf(
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_OUTCOME to outcome,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_DISPATCH_DELAY_MS to dispatchDelayMs,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS to longestBlockMs,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS to totalBlockedMs,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT to blockCount,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_BLOCK_THRESHOLD_MS to blockThresholdMs,
            EmbInteractionResponsivenessAttributes.INTERACTION_RESPONSIVENESS_PROBE_INTERVAL_MS to probeIntervalMs,
        ).toNonNullMap()
    }

    /**
     * Experimental focal moment span: a focal moment that a vital marked for report. Recorded as a private span whose start/end bound
     * the moment; the attributes are how it ended and the [vitals] over its window, written on its end.
     */
    class FocalMoment(
        type: String,
        outcome: String,
        vitals: Map<String, Any>,
    ) : SchemaType(
        telemetryType = EmbType.Performance.FocalMoment,
        fixedObjectName = "focal-moment",
    ) {
        override val schemaAttributes: Map<String, Any> = mapOf<String, Any>(
            EmbFocalMomentAttributes.FOCAL_MOMENT_TYPE to type,
            EmbFocalMomentAttributes.FOCAL_MOMENT_OUTCOME to outcome,
        ) + vitals
    }

    class SdkError(snapshot: SdkErrorSnapshot) : SchemaType(
        telemetryType = EmbType.System.SdkError,
        fixedObjectName = "internal-error",
    ) {
        override val schemaAttributes: Map<String, String> = mapOf(
            ExceptionAttributes.EXCEPTION_TYPE to snapshot.top.className,
            ExceptionAttributes.EXCEPTION_STACKTRACE to snapshot.top.frames.joinToString("\n"),
            ExceptionAttributes.EXCEPTION_MESSAGE to (snapshot.top.message ?: ""),
        )
    }

    /**
     * Base [SchemaType] to handle common logic for States. This includes expecting the type [T] as the value of the State
     * whose value can be encoded as a string via [toString], which will be used to presented it in any serialized forms.
     *
     * If the string alone does not identify a value uniquely because they are generated by the SDK and the string form
     * overlaps with values that are derived from app data, those values can implement [SystemStateValue] so that its
     * value type is recorded alongside them to fully represent their uniqueness.
     */
    abstract class State<T : Any>(
        initialValue: T,
        val stateName: String,
    ) : SchemaType(
        telemetryType = EmbType.State,
        fixedObjectName = "state-$stateName",
    ) {
        override val schemaAttributes: Map<String, String> = buildMap {
            put(EmbStateTransitionAttributes.EMB_STATE_INITIAL_VALUE, initialValue.toString())
            valueType(initialValue)?.let { valueType ->
                put(EmbStateTransitionAttributes.EMB_STATE_VALUE_TYPE, valueType)
            }
        }

        companion object {
            /**
             * The value type to record alongside the given state [value], or null if none should be recorded. Only a
             * [SystemStateValue] has a value type.
             */
            fun valueType(value: Any): String? {
                return if (value is SystemStateValue) {
                    EmbStateTransitionAttributes.EmbStateValueTypeValues.SYSTEM
                } else {
                    null
                }
            }
        }
    }

    class NetworkState(
        initialValue: Status,
    ) : State<NetworkState.Status>(initialValue, "network") {
        enum class Status(private val value: String) {
            NotReachable(EmbNetworkStateAttributes.NetworkStatusValues.NOT_REACHABLE),
            Unverified(EmbNetworkStateAttributes.NetworkStatusValues.UNVERIFIED),
            Wifi(EmbNetworkStateAttributes.NetworkStatusValues.WIFI),
            WifiConnecting(EmbNetworkStateAttributes.NetworkStatusValues.WIFI_CONNECTING),
            Wan(EmbNetworkStateAttributes.NetworkStatusValues.WAN),
            WanConnecting(EmbNetworkStateAttributes.NetworkStatusValues.WAN_CONNECTING),
            Unknown(EmbNetworkStateAttributes.NetworkStatusValues.UNKNOWN),
            UnknownConnecting(EmbNetworkStateAttributes.NetworkStatusValues.UNKNOWN_CONNECTING),
            ;

            override fun toString(): String = value
        }
    }

    class PowerState(initialValue: PowerMode) :
        State<PowerState.PowerMode>(initialValue, "power") {
        enum class PowerMode(private val value: String) {
            Normal(EmbPowerStateAttributes.PowerModeValues.NORMAL),
            Low(EmbPowerStateAttributes.PowerModeValues.LOW),
            Unknown(EmbPowerStateAttributes.PowerModeValues.UNKNOWN),
            ;

            override fun toString(): String = value
        }
    }

    class NavigationState(initialValue: Screen) :
        State<NavigationState.Screen>(initialValue, "screen-automatic") {

        /**
         * The value of the navigation state. A screen observed from the app is [Named], with a [name] that can be any arbitrary string.
         * Others, representing state values where there really isn't a screen with a derivable name to map to, are [SystemStateValue]s
         * so we can disambiguate them from screens that happen to share the same string name.
         */
        sealed class Screen(private val name: String) {

            /**
             * A screen with a name derived from the app, e.g. an Activity's class name or the destination set by a navigation library.
             */
            class Named(private val name: String) : Screen(name) {
                override fun equals(other: Any?): Boolean = other is Named && other.name == name

                override fun hashCode(): Int = name.hashCode()
            }

            /**
             * No screen has been observed since the SDK started.
             */
            object Initializing : Screen("Initializing"), SystemStateValue

            /**
             * The app is in the background so no screen is visible.
             */
            object Backgrounded : Screen("Backgrounded"), SystemStateValue

            /**
             * A navigation controller has been attached but has not reported a destination, so no screen is considered visible.
             */
            object NavControllerInitializing : Screen("NavController Initializing"), SystemStateValue

            override fun toString(): String = name
        }
    }

    /**
     * A custom telemetry type. This allows the hybrid SDKs (and others) to pass in custom
     * telemetry schemas if required.
     */
    class Custom(
        type: String,
        subType: String,
        attributes: TelemetryAttributes,
        sendMode: SendMode,
    ) : SchemaType(
        telemetryType = EmbType.Custom(type, subType, sendMode),
    ) {
        override val schemaAttributes: Map<String, Any> = attributes.snapshot()
    }
}

@Suppress("UNCHECKED_CAST")
private fun <K, V> Map<K, V?>.toNonNullMap(): Map<K, V> {
    return filter { it.value != null } as Map<K, V>
}
