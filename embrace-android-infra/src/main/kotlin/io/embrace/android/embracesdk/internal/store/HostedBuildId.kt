package io.embrace.android.embracesdk.internal.store

/**
 * A build identifier a hosted SDK reported as an envelope resource extra, kept under the [key] it was reported with.
 */
data class HostedBuildId(
    val key: String,
    val value: String,
) {
    companion object {
        const val KEY_UNITY_BUILD_ID: String = "unity_build_id"
        const val KEY_JAVASCRIPT_PATCH_NUMBER: String = "javascript_patch_number"
        val KEYS: Set<String> = setOf(KEY_UNITY_BUILD_ID, KEY_JAVASCRIPT_PATCH_NUMBER)
    }
}
