package io.embrace.android.embracesdk.internal.perfetto.report

import io.embrace.android.embracesdk.internal.perfetto.stats.ComparisonReport
import io.embrace.android.embracesdk.internal.perfetto.stats.IterationsReport
import io.embrace.android.embracesdk.internal.perfetto.stats.StatsReport

/** Renders one trace's report in whichever format was asked for. */
internal fun render(format: ReportFormat, report: StatsReport): String = when (format) {
    ReportFormat.Markdown -> renderMarkdown(report)
    ReportFormat.Json -> renderJson(report)
    ReportFormat.Html -> renderHtml(report)
}

/** Renders a whole run's aggregate in whichever format was asked for. */
internal fun renderIterations(format: ReportFormat, report: IterationsReport): String = when (format) {
    ReportFormat.Markdown -> renderIterationsMarkdown(report)
    ReportFormat.Json -> renderIterationsJson(report)
    ReportFormat.Html -> renderIterationsHtml(report)
}

/** Renders two runs set against each other in whichever format was asked for. */
internal fun renderComparison(format: ReportFormat, report: ComparisonReport): String = when (format) {
    ReportFormat.Markdown -> renderComparisonMarkdown(report)
    ReportFormat.Json -> renderComparisonJson(report)
    ReportFormat.Html -> renderComparisonHtml(report)
}
