package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import okio.ByteString

/**
 * Converts this message to state, using [deviceId] and [installTimestampMs] in place of the stored values.
 */
fun PersistedSdkStateProto.toPersistedSdkState(deviceId: String, installTimestampMs: Long): PersistedSdkState =
    PersistedSdkState(
        deviceId = deviceId,
        installTimestampMs = installTimestampMs,
        userId = user_id,
        sessionProperties = session_properties,
        userSession = user_session?.toUserSession(),
        hostedSdkVersion = hosted_sdk_version,
        hostedPlatformVersion = hosted_platform_version,
        rnBundleUrl = rn_bundle_url,
        rnBundleId = rn_bundle_id,
        appVersionStartupScope = app_version_startup_scope,
        hostedBuildId = hosted_build_id?.let { HostedBuildId(it.key, it.value_) },
    )

/**
 * Converts this state to a message. Unknown fields in [base] are kept; deprecated user fields are
 * cleared.
 */
fun PersistedSdkState.toProto(base: PersistedSdkStateProto): PersistedSdkStateProto = base.copy(
    device_id = deviceId,
    install_timestamp_ms = installTimestampMs,
    user_id = userId,
    user_email = null,
    user_name = null,
    user_personas = null,
    session_properties = sessionProperties,
    user_session = userSession?.toProto(base.user_session),
    hosted_sdk_version = hostedSdkVersion,
    hosted_platform_version = hostedPlatformVersion,
    rn_bundle_url = rnBundleUrl,
    rn_bundle_id = rnBundleId,
    app_version_startup_scope = appVersionStartupScope,
    hosted_build_id = hostedBuildId?.let { HostedBuildIdProto(key = it.key, value_ = it.value) },
)

private fun UserSessionProto.toUserSession(): UserSessionMetadata.Classified = UserSessionMetadata.Classified(
    startTimeMs = start_time_ms,
    userSessionId = user_session_id,
    userSessionNumber = user_session_number,
    maxDurationSecs = max_duration_secs,
    inactivityTimeoutSecs = inactivity_timeout_secs,
    partIndex = part_index,
    lastActivityMs = last_activity_ms,
    isBackgroundOnly = is_background_only,
)

/**
 * Unknown fields in [base] describe a specific user session, so they are only kept while that session continues.
 */
private fun UserSessionMetadata.Classified.toProto(base: UserSessionProto?): UserSessionProto = UserSessionProto(
    start_time_ms = startTimeMs,
    user_session_id = userSessionId,
    user_session_number = userSessionNumber,
    max_duration_secs = maxDurationSecs,
    inactivity_timeout_secs = inactivityTimeoutSecs,
    part_index = partIndex,
    last_activity_ms = lastActivityMs,
    is_background_only = isBackgroundOnly,
    unknownFields = base?.takeIf { it.user_session_id == userSessionId }?.unknownFields ?: ByteString.EMPTY,
)
