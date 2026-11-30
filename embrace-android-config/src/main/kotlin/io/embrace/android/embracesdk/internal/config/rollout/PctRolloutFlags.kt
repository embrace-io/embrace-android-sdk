package io.embrace.android.embracesdk.internal.config.rollout

import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig

/**
 * Pct flags whose partial rollouts are reported, keyed by the code sent in payloads.
 */
internal val PCT_ROLLOUT_FLAGS: List<Pair<String, (RemoteConfig) -> Float?>> = listOf(
    "mfp" to { it.pctMultiFilePersistenceEnabled }, // pct_multi_file_persistence_enabled
    "okt" to { it.otelKotlinSdkConfig?.pctEnabled }, // otel_kotlin_sdk.pct_enabled
    STATE_V2_ROLLOUT_CODE to { it.pctStateV2Enabled }, // pct_state_v2_enabled
)

/**
 * The code of the one flag here that needs more than its percentage before what it names runs on a device.
 */
internal const val STATE_V2_ROLLOUT_CODE: String = "ast"
