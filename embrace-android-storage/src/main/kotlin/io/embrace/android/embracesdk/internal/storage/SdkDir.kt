package io.embrace.android.embracesdk.internal.storage

/**
 * A directory the SDK may create under its storage root. Anything under the root that isn't declared here is an
 * orphan that can be deleted at any time.
 *
 * @param parent the directory this one sits in. null for root
 * @param dirName the name of this directory within its parent
 * @param allowedEntries whether an entry may exist in this directory, given its path relative to this directory as
 * a list of name segments. Only consulted for directories with no declared children.
 * @param sweepRequiresStale whether items in this directory are written concurrently, meaning entries may only be
 * removed once older than process start
 */
enum class SdkDir(
    val parent: SdkDir?,
    val dirName: String,
    val allowedEntries: (List<String>) -> Boolean = { true },
    val sweepRequiresStale: Boolean = true,
) {

    /**
     * The most recent remote config response, its etag and its binary cache
     */
    RemoteConfig(null, "remote_config", ::isRemoteConfigEntry),

    /**
     * State that persists across launches, such as ordinals and the crash marker
     */
    InstallState(null, "install_state", ::isInstallStateEntry),

    /**
     * Holds every directory that contains telemetry
     */
    Telemetry(null, "telemetry", sweepRequiresStale = false),

    /**
     * Complete payloads that are ready to send
     */
    TelemetryReady(Telemetry, "ready", ::isPayloadEntry),

    /**
     * Holds telemetry that is not yet ready to send
     */
    TelemetryPending(Telemetry, "pending", sweepRequiresStale = false),

    /**
     * Incomplete payloads that are periodically snapshotted
     */
    TelemetryPendingSnapshots(TelemetryPending, "snapshots", ::isPayloadEntry),

    /**
     * Session telemetry grouped under one directory per session part
     */
    TelemetryPendingSessionParts(TelemetryPending, "session_parts", ::isSessionPartEntry),

    /**
     * Native crash reports
     */
    TelemetryPendingNativeCrashes(TelemetryPending, "native_crashes", ::isPayloadEntry),

    /**
     * Cached log envelopes
     */
    TelemetryLogEnvelopes(Telemetry, "log_envelopes", ::isPayloadEntry),
}
