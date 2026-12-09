package io.embrace.android.embracesdk.internal.perfetto.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ReportFormatTest {

    @Test
    fun `a run's aggregate renders in every format, rather than only the one it is usually asked for`() {
        val report = iterationsReport()
        assertTrue(renderIterations(ReportFormat.Markdown, report).startsWith("# Perfetto iteration statistics"))
        assertTrue(renderIterations(ReportFormat.Json, report).startsWith("{"))
        assertTrue(renderIterations(ReportFormat.Html, report).startsWith("<!doctype html>"))
    }

    @Test
    fun `a flag names one format exactly, rather than any spelling of it`() {
        assertEquals(ReportFormat.Markdown, ReportFormat.from("markdown"))
        assertEquals(ReportFormat.Json, ReportFormat.from("json"))
        assertEquals(ReportFormat.Html, ReportFormat.from("html"))
        listOf("JSON", "Json", " json", "md", "htm", "").forEach { flag -> assertNull(flag, ReportFormat.from(flag)) }
    }
}
