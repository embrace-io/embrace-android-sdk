package io.embrace.android.embracesdk.internal.arch.destination

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeLogRecord
import io.embrace.android.embracesdk.fakes.FakeOpenTelemetryLogger
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.state.StateContextKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

internal class TelemetryDestinationImplStateTest {

    private val clock = FakeClock(currentTime = 50_000)
    private val logger = FakeOpenTelemetryLogger()

    @Test
    fun `log given no time is marked as the SDK's with one time`() {
        val log = addLog(SchemaType.Log(TelemetryAttributes()))

        assertEquals(false, log.context?.get(StateContextKeys.SDK_LOG))
        assertEquals(clock.now().millisToNanos(), log.timestamp)
        assertEquals(clock.now().millisToNanos(), log.observedTimestamp)
    }

    @Test
    fun `log given a time is marked and observed now`() {
        val log = addLog(SchemaType.Log(TelemetryAttributes()), timestampMs = 1_000)

        assertEquals(true, log.context?.get(StateContextKeys.SDK_LOG))
        assertEquals(1_000L.millisToNanos(), log.timestamp)
        assertEquals(clock.now().millisToNanos(), log.observedTimestamp)
    }

    @Test
    fun `zero timestamp sets the given time flag`() {
        val log = addLog(SchemaType.Log(TelemetryAttributes()), timestampMs = 0, stateCapture = false)

        assertEquals(true, log.context?.get(StateContextKeys.SDK_LOG))
        assertEquals(clock.now().millisToNanos(), log.observedTimestamp)
    }

    @Test
    fun `native crash carries the stamp it was handed`() {
        val stamp = StateLogStamp(StateSnapshot(3, listOf(StateEntry("network", "wifi", false)), 0), setOf("network"))
        val log = addLog(SchemaType.NativeCrash(TelemetryAttributes()), timestampMs = 1_000, stateStamp = stamp)

        assertSame(stamp, log.context?.get(StateContextKeys.LOG_STAMP))
        assertEquals(true, log.context?.get(StateContextKeys.SDK_LOG))
    }

    @Test
    fun `native crash with nothing read carries an empty stamp`() {
        val log = addLog(SchemaType.NativeCrash(TelemetryAttributes()), timestampMs = 1_000)

        assertSame(StateContextKeys.NO_STAMP, log.context?.get(StateContextKeys.LOG_STAMP))
    }

    @Test
    fun `exit record carries an empty stamp`() {
        val log = addLog(aeiLog(), timestampMs = 1_000)

        assertSame(StateContextKeys.NO_STAMP, log.context?.get(StateContextKeys.LOG_STAMP))
    }

    @Test
    fun `logs of other processes are not marked without state capture`() {
        val stamp = StateLogStamp(StateSnapshot(3, listOf(StateEntry("network", "wifi", false)), 0), emptySet())
        val crash =
            addLog(SchemaType.NativeCrash(TelemetryAttributes()), timestampMs = 1_000, stateStamp = stamp, stateCapture = false)
        val exit = addLog(aeiLog(), stateCapture = false)

        assertNull(crash.context?.get(StateContextKeys.LOG_STAMP))
        assertEquals(true, crash.context?.get(StateContextKeys.SDK_LOG))
        assertNull(exit.context?.get(StateContextKeys.LOG_STAMP))
        assertEquals(false, exit.context?.get(StateContextKeys.SDK_LOG))
    }

    @Test
    fun `ordinary log is never handed a stamp`() {
        val log = addLog(SchemaType.Log(TelemetryAttributes()), timestampMs = 1_000)

        assertNull(log.context?.get(StateContextKeys.LOG_STAMP))
    }

    private fun addLog(
        schemaType: SchemaType,
        timestampMs: Long? = null,
        stateStamp: StateLogStamp? = null,
        stateCapture: Boolean = true,
    ): FakeLogRecord {
        TelemetryDestinationImpl(
            clock = clock,
            spanService = FakeSpanService(),
            loggerSupplier = { logger },
            currentSessionPartSpan = FakeCurrentSessionPartSpan(),
            stateCaptureEnabled = stateCapture,
        ).addLog(
            schemaType = schemaType,
            severity = LogSeverity.INFO,
            message = "message",
            timestampMs = timestampMs,
            stateStamp = stateStamp,
        )
        return logger.logs.last()
    }

    private fun aeiLog() = SchemaType.AeiLog(
        sessionPartId = null,
        sessionIdError = null,
        importance = null,
        pss = null,
        reason = null,
        rss = null,
        status = null,
        timestamp = null,
        description = null,
        traceStatus = null,
        crashNumber = null,
        aeiNumber = null,
        userSessionId = null,
    )
}
