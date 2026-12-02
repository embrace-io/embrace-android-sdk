package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeStateSnapshotSource
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.state.StateContextKeys
import io.embrace.android.embracesdk.internal.otel.state.StateOtelConfig
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.InstrumentationScopeInfo
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class EmbraceLogRecordProcessorStateTest {

    private lateinit var exporter: FakeLogRecordExporter
    private lateinit var source: FakeStateSnapshotSource
    private lateinit var clock: FakeClock

    @Before
    fun setUp() {
        exporter = FakeLogRecordExporter()
        source = FakeStateSnapshotSource()
        clock = FakeClock(currentTime = 1_700_000_000_000)
    }

    @Test
    fun `stored copy carries the packed stamp and number as text`() {
        recordNetworkAndScreen()
        createProcessor().onEmit(appLog(), rootContext())

        val stored = exporter.storedCopies.single().attributeMap()
        assertEquals("network=wifi;screen~Main", stored[StateAttributeKeys.PACKED])
        assertEquals("2", stored[StateAttributeKeys.SEQ])
        assertTrue(stored.keys.none { it.startsWith(StateAttributeKeys.VALUE_PREFIX) })
        assertTrue(stored.keys.none { it.startsWith(StateAttributeKeys.VALUE_TYPE_PREFIX) })
    }

    @Test
    fun `record gets the plain stamp after the stored copy and before app exporters`() {
        recordNetworkAndScreen()
        val log = appLog()
        createProcessor().onEmit(log, rootContext())

        assertEquals(listOf("store", "app"), exporter.calls)
        val exported = exporter.appExportedLogs.single().attributes
        assertEquals(2L, exported[StateAttributeKeys.SEQ])
        assertEquals("wifi", exported[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertEquals("system", exported[StateAttributeKeys.VALUE_TYPE_PREFIX + "screen"])
        assertEquals("Main", exported[StateAttributeKeys.VALUE_PREFIX + "screen"])
        assertNull(exported[StateAttributeKeys.PACKED])
        assertNull(log.attributes[StateAttributeKeys.PACKED])
    }

    @Test
    fun `plain attributes are appended in seq, type, value order`() {
        recordNetworkAndScreen()
        val log = appLog().apply { setStringAttribute("own", "attribute") }
        createProcessor().onEmit(log, rootContext())

        val keys = log.attributes.keys.toList()
        assertTrue(keys.indexOf("own") < keys.indexOf(StateAttributeKeys.SEQ))
        assertEquals(
            listOf(
                StateAttributeKeys.SEQ,
                StateAttributeKeys.VALUE_PREFIX + "network",
                StateAttributeKeys.VALUE_TYPE_PREFIX + "screen",
                StateAttributeKeys.VALUE_PREFIX + "screen",
            ),
            keys.takeLast(4),
        )
    }

    @Test
    fun `plain attributes skipped when the app has no log receivers`() {
        recordNetworkAndScreen()
        val log = appLog()
        createProcessor(appLogReceivers = false).onEmit(log, rootContext())

        assertTrue(log.attributes.keys.none(StateAttributeKeys::isReserved))
        assertEquals("2", exporter.storedCopies.single().attributeMap()[StateAttributeKeys.SEQ])
    }

    @Test
    fun `plain attributes written despite a failed store`() {
        recordNetworkAndScreen()
        exporter.storeResult = StoreDataResult.FAILURE
        val log = appLog()
        createProcessor().onEmit(log, rootContext())

        assertEquals(listOf("store"), exporter.calls)
        assertEquals(2L, log.attributes[StateAttributeKeys.SEQ])
        assertEquals("wifi", log.attributes[StateAttributeKeys.VALUE_PREFIX + "network"])
    }

    @Test
    fun `empty snapshot adds nothing`() {
        val log = appLog()
        createProcessor().onEmit(log, rootContext())

        assertTrue(exporter.storedCopies.single().attributeMap().keys.none(StateAttributeKeys::isReserved))
        assertTrue(log.attributes.keys.none(StateAttributeKeys::isReserved))
    }

    @Test
    fun `stamp read once per log`() {
        recordNetworkAndScreen()
        createProcessor().onEmit(appLog(), rootContext())

        assertEquals(1, source.currentReads)
    }

    @Test
    fun `stamp in the context replaces the current one and carries stale marks`() {
        recordNetworkAndScreen()
        val dead = StateSnapshot(7, listOf(StateEntry("network", "none", false), StateEntry("power", "low", false)), 0)
        val context = rootContext().set(StateContextKeys.LOG_STAMP, StateLogStamp(dead, setOf("network")))
        val log = appLog()
        createProcessor().onEmit(log, context)

        val stored = exporter.storedCopies.single().attributeMap()
        assertEquals("network=none;power=low", stored[StateAttributeKeys.PACKED])
        assertEquals("7", stored[StateAttributeKeys.SEQ])
        assertEquals("true", stored[StateAttributeKeys.STALE_PREFIX + "network"])
        assertNull(stored[StateAttributeKeys.STALE_PREFIX + "power"])

        assertEquals(7L, log.attributes[StateAttributeKeys.SEQ])
        assertEquals(true, log.attributes[StateAttributeKeys.STALE_PREFIX + "network"])
        assertEquals(
            listOf(
                StateAttributeKeys.SEQ,
                StateAttributeKeys.STALE_PREFIX + "network",
                StateAttributeKeys.VALUE_PREFIX + "network",
                StateAttributeKeys.VALUE_PREFIX + "power",
            ),
            log.attributes.keys.toList().takeLast(4),
        )
        assertEquals(0, source.currentReads)
    }

    @Test
    fun `log marked with an empty stamp gets none`() {
        recordNetworkAndScreen()
        val log = appLog()
        createProcessor().onEmit(log, rootContext().set(StateContextKeys.LOG_STAMP, StateContextKeys.NO_STAMP))

        assertTrue(exporter.storedCopies.single().attributeMap().keys.none(StateAttributeKeys::isReserved))
        assertTrue(log.attributes.keys.none(StateAttributeKeys::isReserved))
    }

    @Test
    fun `reserved keys set by the app are stripped from copy and record`() {
        recordNetworkAndScreen()
        val log = appLog().apply {
            setStringAttribute(StateAttributeKeys.VALUE_PREFIX + "network", "spoofed")
            setStringAttribute(StateAttributeKeys.SEQ, "99")
            setStringAttribute(StateAttributeKeys.STEM + "custom", "mine")
        }
        createProcessor().onEmit(log, rootContext())

        val stored = exporter.storedCopies.single().attributeMap()
        assertEquals("2", stored[StateAttributeKeys.SEQ])
        assertNull(stored[StateAttributeKeys.STEM + "custom"])
        assertNull(stored[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertEquals(2L, log.attributes[StateAttributeKeys.SEQ])
        assertEquals("wifi", log.attributes[StateAttributeKeys.VALUE_PREFIX + "network"])
        assertNull(log.attributes[StateAttributeKeys.STEM + "custom"])
    }

    @Test
    fun `reserved keys stripped when no snapshot exists`() {
        val log = appLog().apply { setStringAttribute(StateAttributeKeys.STEM + "custom", "mine") }
        createProcessor(appLogReceivers = false).onEmit(log, rootContext())

        assertNull(exporter.storedCopies.single().attributeMap()[StateAttributeKeys.STEM + "custom"])
        assertNull(log.attributes[StateAttributeKeys.STEM + "custom"])
    }

    @Test
    fun `with state capture disabled, a log that has no timestamp follows the original inline path unchanged`() {
        val log = appLog().apply { setStringAttribute(StateAttributeKeys.STEM + "custom", "mine") }
        createProcessor(stateCapture = false).onEmit(log, rootContext())

        assertEquals(listOf("inline"), exporter.calls)
        assertEquals("mine", log.attributes[StateAttributeKeys.STEM + "custom"])
    }

    @Test
    fun `SDK log with the time flag gets the observed time attribute on the copy only`() {
        val log = sdkLog().apply {
            timestamp = 1
            observedTimestamp = 5_000_000_000
        }
        createProcessor().onEmit(log, rootContext().set(StateContextKeys.SDK_LOG, true))

        assertEquals("5000000000", exporter.storedCopies.single().attributeMap()[StateAttributeKeys.OBSERVED_TIME])
        assertNull(log.attributes[StateAttributeKeys.OBSERVED_TIME])
    }

    @Test
    fun `observed time attribute does not need state capture`() {
        val log = sdkLog().apply {
            timestamp = 0
            observedTimestamp = 5_000_000_000
        }
        createProcessor(stateCapture = false).onEmit(log, rootContext().set(StateContextKeys.SDK_LOG, true))

        assertEquals(listOf("store", "app"), exporter.calls)
        val stored = exporter.storedCopies.single().attributeMap()
        assertEquals("5000000000", stored[StateAttributeKeys.OBSERVED_TIME])
        assertTrue(stored.keys.none(StateAttributeKeys::isReserved))
    }

    @Test
    fun `timestamped app record uses the handling clock for observed time`() {
        val log = appLog().apply { timestamp = 1 }
        createProcessor(stateCapture = false).onEmit(log, rootContext())

        assertEquals(
            clock.now().millisToNanos().toString(),
            exporter.storedCopies.single().attributeMap()[StateAttributeKeys.OBSERVED_TIME],
        )
    }

    @Test
    fun `app record without a time gets no observed time`() {
        val log = appLog().apply { timestamp = null }
        createProcessor(stateCapture = false).onEmit(log, rootContext())

        assertEquals(listOf("inline"), exporter.calls)
        assertNull(log.attributes[StateAttributeKeys.OBSERVED_TIME])
    }

    @Test
    fun `SDK log with a timestamp but not given a time gets no observed time`() {
        val log = sdkLog().apply { timestamp = 1 }
        createProcessor().onEmit(log, rootContext().set(StateContextKeys.SDK_LOG, false))

        assertNull(exporter.storedCopies.single().attributeMap()[StateAttributeKeys.OBSERVED_TIME])
    }

    @Test
    fun `an unmarked timed record counts as the app's even when its logger uses the SDK scope name`() {
        val log = sdkLog().apply { timestamp = 1 }
        createProcessor(stateCapture = false).onEmit(log, rootContext())

        assertEquals(
            clock.now().millisToNanos().toString(),
            exporter.storedCopies.single().attributeMap()[StateAttributeKeys.OBSERVED_TIME],
        )
    }

    @Test
    fun `app-set observed time key is dropped from the copy`() {
        val log = appLog().apply { setStringAttribute(StateAttributeKeys.OBSERVED_TIME, "123") }
        createProcessor(stateCapture = false).onEmit(log, rootContext())

        assertNull(exporter.storedCopies.single().attributeMap()[StateAttributeKeys.OBSERVED_TIME])
        assertEquals("123", log.attributes[StateAttributeKeys.OBSERVED_TIME])
    }

    @Test
    fun `SDK observed time replaces an app-set value on the copy`() {
        val log = appLog().apply {
            timestamp = 1
            setStringAttribute(StateAttributeKeys.OBSERVED_TIME, "123")
        }
        createProcessor().onEmit(log, rootContext())

        val stored = exporter.storedCopies.single().attributes.orEmpty().filter { it.key == StateAttributeKeys.OBSERVED_TIME }
        assertEquals(listOf(clock.now().millisToNanos().toString()), stored.map { it.data })
        assertEquals("123", log.attributes[StateAttributeKeys.OBSERVED_TIME])
    }

    @Test
    fun `record for app receivers only is never stored`() {
        recordNetworkAndScreen()
        val log = sdkLog()
        createProcessor().onEmit(log, rootContext().set(StateContextKeys.APP_ONLY_RECORD, true))

        assertEquals(listOf("app"), exporter.calls)
        assertTrue(exporter.storedCopies.isEmpty())
        assertNotNull(log.attributes[LogAttributes.LOG_RECORD_UID])
        assertNull(log.attributes[SESSION_KEY])
        assertFalse(log.attributes.containsKey(StateAttributeKeys.PACKED))
        assertEquals(0, source.currentReads)
    }

    @Test
    fun `a record id already on an app only record is replaced by the SDK's own`() {
        val log = sdkLog().apply {
            setStringAttribute(LogAttributes.LOG_RECORD_UID, "declared-by-a-state")
        }
        createProcessor().onEmit(log, rootContext().set(StateContextKeys.APP_ONLY_RECORD, true))

        val recordId = checkNotNull(log.attributes[LogAttributes.LOG_RECORD_UID])
        assertNotEquals("declared-by-a-state", recordId)
    }

    @Test
    fun `app only mark is ignored without state capture`() {
        val log = sdkLog()
        createProcessor(stateCapture = false).onEmit(log, rootContext().set(StateContextKeys.APP_ONLY_RECORD, true))

        assertEquals(listOf("inline"), exporter.calls)
    }

    private fun recordNetworkAndScreen() {
        source.record(100, StateEntry("network", "wifi", false))
        source.record(200, StateEntry("screen", "Main", true))
    }

    private fun createProcessor(stateCapture: Boolean = true, appLogReceivers: Boolean = true): EmbraceLogRecordProcessor {
        val external = ExternalOtelConfig().apply {
            if (appLogReceivers) {
                addLogExporter(FakeLogRecordExporter())
            }
        }
        return EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { mapOf(SESSION_KEY to "session") },
            logRecordExporter = exporter,
            clock = clock,
            stateConfig = if (stateCapture) StateOtelConfig(source, null, external) else null,
        )
    }

    private fun appLog() = FakeReadWriteLogRecord(instrumentationScopeInfo = Scope("app.scope"))

    private fun sdkLog() = FakeReadWriteLogRecord(instrumentationScopeInfo = Scope(SDK_SCOPE))

    private fun Log.attributeMap(): Map<String, String?> = attributes.orEmpty().associate { it.key.orEmpty() to it.data }

    private class Scope(override val name: String) : InstrumentationScopeInfo {
        override val attributes: Map<String, Any> = emptyMap()
        override val schemaUrl: String? = null
        override val version: String? = null
        override val droppedAttributesCount: Int = 0
    }

    private companion object {
        const val SDK_SCOPE = "sdk.scope"
        const val SESSION_KEY = "session.id"
    }
}
