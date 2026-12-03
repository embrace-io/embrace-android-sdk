package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.embrace.android.embracesdk.internal.state.StateStamp
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class EmbraceLogRecordProcessorStateTest {

    private lateinit var exporter: FakeLogRecordExporter
    private lateinit var clock: FakeClock
    private lateinit var source: FakeSnapshotSource

    @Before
    fun setUp() {
        exporter = FakeLogRecordExporter()
        clock = FakeClock()
        source = FakeSnapshotSource(CURRENT)
    }

    @Test
    fun `stored copy gets packed state before plain attributes are written to the record`() {
        val log = FakeReadWriteLogRecord().apply { setStringAttribute("custom", "attr") }
        createProcessor().onEmit(log, sdkLog())

        val copy = exporter.embraceCopies.single()
        assertEquals("network=wifi;screen-automatic~Initializing", copy.attributes?.findAttributeValue("emb.app.state.packed"))
        assertEquals("7", copy.attributes?.findAttributeValue("emb.app.state.seq"))
        assertEquals("attr", copy.attributes?.findAttributeValue("custom"))
        // the copy was made before the plain form went on the record
        assertTrue(checkNotNull(copy.attributes).none { it.key.orEmpty().startsWith("emb.app.state.value") })

        assertSame(log, exporter.appOnlyLogs.single())
        assertEquals(7L, log.attributes["emb.app.state.seq"])
        assertEquals("wifi", log.attributes["emb.app.state.value.network"])
        assertEquals("Initializing", log.attributes["emb.app.state.value.screen-automatic"])
        assertEquals("system", log.attributes["emb.app.state.value_type.screen-automatic"])
        assertFalse(log.attributes.containsKey("emb.app.state.value_type.network"))
        assertFalse(log.attributes.containsKey("emb.app.state.packed"))
        assertTrue(exporter.exportedLogs.isEmpty())
    }

    @Test
    fun `plain attributes are ordered qualifier first`() {
        val log = FakeReadWriteLogRecord().apply { setStringAttribute("custom", "attr") }
        val dead = StateStamp(CURRENT, listOf("network"))
        createProcessor().onEmit(log, SdkLogMark.ofOtherProcess(givenTime = false, state = dead).on(currentContext()))

        assertEquals(
            listOf(
                "custom",
                "emb.app.state.seq",
                "emb.app.state.stale.network",
                "emb.app.state.value.network",
                "emb.app.state.value_type.screen-automatic",
                "emb.app.state.value.screen-automatic",
            ),
            log.attributes.keys.filter { it == "custom" || it.startsWith("emb.app.state.") },
        )
    }

    @Test
    fun `no log receivers means no plain attributes`() {
        val log = FakeReadWriteLogRecord()
        createProcessor(plainForm = false).onEmit(log, sdkLog())

        assertEquals("7", exporter.embraceCopies.single().attributes?.findAttributeValue("emb.app.state.seq"))
        assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })
    }

    @Test
    fun `empty snapshot leaves logs unstamped on the fast export path`() {
        source.snapshot = StateSnapshot.EMPTY
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, sdkLog())

        assertSame(log, exporter.exportedLogs.single())
        assertTrue(exporter.embraceCopies.isEmpty())
        assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })
    }

    @Test
    fun `unmarked records are stamped too`() {
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, currentContext())

        assertEquals("7", exporter.embraceCopies.single().attributes?.findAttributeValue("emb.app.state.seq"))
        assertEquals("wifi", log.attributes["emb.app.state.value.network"])
    }

    @Test
    fun `app attributes with the reserved prefix are removed or overwritten`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("emb.app.state.packed", "spoofed")
            setStringAttribute("emb.app.state.value.network", "spoofed")
            setStringAttribute("emb.app.state.custom", "spoofed")
            setStringAttribute("emb.state.network", "kept")
        }
        createProcessor().onEmit(log, currentContext())

        val copy = checkNotNull(exporter.embraceCopies.single().attributes)
        assertEquals("network=wifi;screen-automatic~Initializing", copy.findAttributeValue("emb.app.state.packed"))
        assertNull(copy.findAttributeValue("emb.app.state.custom"))
        assertNull(copy.findAttributeValue("emb.app.state.value.network"))
        assertEquals("kept", copy.findAttributeValue("emb.state.network"))

        assertFalse(log.attributes.containsKey("emb.app.state.packed"))
        assertFalse(log.attributes.containsKey("emb.app.state.custom"))
        assertEquals("wifi", log.attributes["emb.app.state.value.network"])
        assertEquals("kept", log.attributes["emb.state.network"])
    }

    @Test
    fun `store failure still writes plain attributes`() {
        exporter.storeResult = StoreDataResult.FAILURE
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, sdkLog())

        assertEquals("wifi", log.attributes["emb.app.state.value.network"])
        assertTrue(exporter.appOnlyLogs.isEmpty())
    }

    @Test
    fun `dead-process logs use the supplied state stamp instead of the live snapshot`() {
        val dead = StateStamp(
            StateSnapshot.of(sequence = 42, names = listOf("network"), values = listOf("none"), generated = listOf(false)),
            listOf("network"),
        )
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, SdkLogMark.ofOtherProcess(givenTime = false, state = dead).on(currentContext()))

        val copy = checkNotNull(exporter.embraceCopies.single().attributes)
        assertEquals("network=none", copy.findAttributeValue("emb.app.state.packed"))
        assertEquals("42", copy.findAttributeValue("emb.app.state.seq"))
        assertEquals("true", copy.findAttributeValue("emb.app.state.stale.network"))
        assertEquals(42L, log.attributes["emb.app.state.seq"])
        assertEquals(true, log.attributes["emb.app.state.stale.network"])
        assertEquals("none", log.attributes["emb.app.state.value.network"])
        assertFalse(log.attributes.containsKey("emb.app.state.value.screen-automatic"))
    }

    @Test
    fun `dead-process logs without a stamp get no state attributes`() {
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, SdkLogMark.ofOtherProcess(givenTime = false, state = null).on(currentContext()))

        assertSame(log, exporter.exportedLogs.single())
        assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })

        // and the log that follows it is stamped with this process's state as ever
        val next = FakeReadWriteLogRecord()
        createProcessor().onEmit(next, sdkLog())
        assertEquals("wifi", next.attributes["emb.app.state.value.network"])
    }

    @Test
    fun `app-only records skip metadata and stamping`() {
        val log = FakeReadWriteLogRecord()
        createProcessor().onEmit(log, SdkLogMark.forAppReceiversOnly().on(currentContext()))

        assertSame(log, exporter.appOnlyLogs.single())
        assertTrue(exporter.embraceCopies.isEmpty())
        assertTrue(exporter.exportedLogs.isEmpty())
        assertFalse(log.attributes.containsKey(METADATA_KEY))
        assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })
    }

    @Test
    fun `app-only records always get a fresh record id`() {
        val log = FakeReadWriteLogRecord().apply { setStringAttribute(LogAttributes.LOG_RECORD_UID, "supplied") }
        createProcessor().onEmit(log, SdkLogMark.forAppReceiversOnly().on(currentContext()))

        val id = log.attributes[LogAttributes.LOG_RECORD_UID]
        assertTrue(id is String && id.isNotEmpty() && id != "supplied")

        // any other record keeps an id it already has
        val own = FakeReadWriteLogRecord().apply { setStringAttribute(LogAttributes.LOG_RECORD_UID, "supplied") }
        createProcessor(stamped = false).onEmit(own, sdkLog())
        assertEquals("supplied", own.attributes[LogAttributes.LOG_RECORD_UID])
    }

    @Test
    fun `explicit-time sdk logs add observed time to the stored copy only`() {
        val log = FakeReadWriteLogRecord(timestamp = 5L, observedTimestamp = 99L)
        createProcessor(stamped = false).onEmit(log, sdkLog(givenTime = true))

        assertEquals("99", exporter.embraceCopies.single().attributes?.findAttributeValue(OBSERVED_TIME))
        assertFalse(log.attributes.containsKey(OBSERVED_TIME))
        assertSame(log, exporter.appOnlyLogs.single())
    }

    @Test
    fun `implicit-time sdk logs get no observed time attribute`() {
        val log = FakeReadWriteLogRecord(timestamp = 99L, observedTimestamp = 99L)
        createProcessor(stamped = false).onEmit(log, sdkLog(givenTime = false))

        assertSame(log, exporter.exportedLogs.single())
        assertTrue(exporter.embraceCopies.isEmpty())
    }

    @Test
    fun `app records get observed time only with an explicit timestamp`() {
        clock.setCurrentTime(1_234)
        val timed = FakeReadWriteLogRecord(timestamp = 5L, observedTimestamp = 7L)
        val untimed = FakeReadWriteLogRecord(timestamp = 0L)
        with(createProcessor(stamped = false)) {
            onEmit(timed, currentContext())
            onEmit(untimed, currentContext())
        }

        // the clock is read as the record is handled, whatever the record says of when it was observed
        assertEquals(1_234L.millisToNanos().toString(), exporter.embraceCopies.single().attributes?.findAttributeValue(OBSERVED_TIME))
        assertEquals(7L, timed.observedTimestamp)
        assertSame(untimed, exporter.exportedLogs.single())
    }

    @Test
    fun `app-set observed time attribute is stripped from the stored copy but kept on the record`() {
        val log = FakeReadWriteLogRecord().apply { setStringAttribute(OBSERVED_TIME, "spoofed") }
        createProcessor(stamped = false).onEmit(log, currentContext())

        assertNull(exporter.embraceCopies.single().attributes?.findAttributeValue(OBSERVED_TIME))
        assertEquals("spoofed", log.attributes[OBSERVED_TIME])
        assertSame(log, exporter.appOnlyLogs.single())
    }

    private fun createProcessor(stamped: Boolean = true, plainForm: Boolean = true) = EmbraceLogRecordProcessor(
        uuidSource = TestUuidSource(),
        metadataProvider = { mapOf(METADATA_KEY to "value") },
        logRecordExporter = exporter,
        clock = clock,
        stateStamp = if (stamped) LogStateStamp(source, plainForm) else null,
    )

    private fun sdkLog(givenTime: Boolean = false): Context = SdkLogMark.ofThisProcess(givenTime).on(currentContext())

    private class FakeSnapshotSource(var snapshot: StateSnapshot) : StateSnapshotSource {
        override fun current(): StateSnapshot = snapshot
        override fun at(timeMs: Long): StateSnapshot? = snapshot
    }

    private companion object {
        const val OBSERVED_TIME = "emb.observed_time_unix_nano"
        const val METADATA_KEY = "emb.session_part_id"

        val CURRENT: StateSnapshot = StateSnapshot.of(
            sequence = 7,
            names = listOf("network", "screen-automatic"),
            values = listOf("wifi", "Initializing"),
            generated = listOf(false, true),
        )
    }
}
