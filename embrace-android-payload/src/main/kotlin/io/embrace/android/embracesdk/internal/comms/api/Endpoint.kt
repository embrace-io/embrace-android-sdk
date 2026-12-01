package io.embrace.android.embracesdk.internal.comms.api

enum class Endpoint(
    val path: String,
    val version: String,
) {
    Logs("logs", "v2"),
    Sessions("spans", "v2"),
    Config("config", "v2"),
    Attachments("attachments", "v2"),
}
