package io.embrace.android.embracesdk.internal.perfetto.report

internal enum class ReportFormat(val flag: String, val extension: String) {
    Markdown("markdown", "md"),
    Json("json", "json"),
    Html("html", "html"),
    ;

    companion object {
        fun from(flag: String): ReportFormat? = entries.firstOrNull { it.flag == flag }
    }
}
