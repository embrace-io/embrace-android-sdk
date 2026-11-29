@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.StateWindow
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.concurrent.thread

/**
 * Stores what a log is handed to the app's exporters as, and what it is stored for Embrace's payload as.
 */
internal class RecordingSplitLogRecordExporter : SplitLogRecordExporter {

    val stored = mutableListOf<Log>()
    val storedOnly = mutableListOf<List<Attribute>>()
    val handedToApp = mutableListOf<Map<String, Any>>()

    override fun store(log: LogRecordData, embraceOnly: List<Attribute>): Boolean {
        stored.add(log.toEmbracePayload(embraceOnly))
        storedOnly.add(embraceOnly)
        return true
    }

    override fun exportToAppExporters(log: LogRecordData) {
        handedToApp.add(log.attributes.toMap())
    }
}

internal fun Log.attributeValue(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun Log.hasAttribute(key: String): Boolean = attributes?.any { it.key == key } == true

internal class LogStateStamperTest {

    private lateinit var window: StateWindow
    private lateinit var split: RecordingSplitLogRecordExporter
    private lateinit var association: StateAssociation
    private var seq = 0L

    @Before
    fun setUp() {
        window = StateWindow()
        split = RecordingSplitLogRecordExporter()
        association = association(appReceivesLogs = true)
    }

    @Test
    fun `a log created while no state has a value gets no state stamp`() {
        val log = emit()

        val stored = split.stored.single()
        assertFalse(stored.hasAttribute(StateAttributes.SEQ))
        assertFalse(stored.hasAttribute(StateAttributes.PACKED))
        assertEquals(listOf(LogAttributes.LOG_RECORD_UID), log.attributes.keys.toList())
        assertEquals(1, split.handedToApp.size)
    }

    @Test
    fun `logs stamped from one snapshot share the same stored attributes, and a change makes new ones`() {
        val processor = processor()
        val context = NoopOpenTelemetry.context.current()
        change("a", "x")
        processor.onEmit(FakeReadWriteLogRecord(), context)
        processor.onEmit(FakeReadWriteLogRecord(), context)
        change("a", "y")
        processor.onEmit(FakeReadWriteLogRecord(), context)

        val (first, second, afterChange) = split.storedOnly
        assertSame(first, second)
        assertNotSame(second, afterChange)
        assertEquals(listOf("1", "a=x"), second.map { it.data })
        assertEquals(listOf("2", "a=y"), afterChange.map { it.data })
    }

    @Test
    fun `the stored copy holds the packed attribute and a text sequence number, and no plain per-state values`() {
        change("a", "x")
        change("b", "y", generated = true)

        val log = emit()

        val stored = split.stored.single()
        assertEquals("a=x;b~y", stored.attributeValue(StateAttributes.PACKED))
        assertEquals("2", stored.attributeValue(StateAttributes.SEQ))
        assertFalse(stored.hasAttribute(StateAttributes.VALUE_PREFIX + "a"))
        assertFalse(stored.hasAttribute(StateAttributes.VALUE_PREFIX + "b"))
        assertFalse(stored.hasAttribute(StateAttributes.VALUE_TYPE_PREFIX + "b"))
        assertFalse(log.attributes.containsKey(StateAttributes.PACKED))
    }

    @Test
    fun `the record handed to the app carries the number as a long and each state's value when the app receives logs`() {
        change("a", "x")
        change("b", "y", generated = true)

        val log = emit()

        assertEquals(2L, log.attributes[StateAttributes.SEQ])
        assertEquals("x", log.attributes[StateAttributes.VALUE_PREFIX + "a"])
        assertEquals("y", log.attributes[StateAttributes.VALUE_PREFIX + "b"])
        assertEquals(StateAttributes.VALUE_TYPE_SYSTEM, log.attributes[StateAttributes.VALUE_TYPE_PREFIX + "b"])
        assertFalse(log.attributes.containsKey(StateAttributes.VALUE_TYPE_PREFIX + "a"))
        assertEquals(log.attributes.toMap(), split.handedToApp.single())
    }

    @Test
    fun `nothing is put on the record when the app receives no logs`() {
        association = association(appReceivesLogs = false)
        change("a", "x")

        val log = emit()

        assertEquals(listOf(LogAttributes.LOG_RECORD_UID), log.attributes.keys.toList())
        assertEquals("1", split.stored.single().attributeValue(StateAttributes.SEQ))
    }

    @Test
    fun `every stamped log holds the values of one snapshot while another thread changes two states in lockstep`() {
        val changes = 20_000
        val writer = thread {
            for (n in 1..changes) {
                change(if (n % 2 == 1) "a" else "b", ((n + 1) / 2).toString())
            }
        }
        repeat(5_000) {
            emit()
        }
        writer.join()

        val stamped = split.stored.filter { it.hasAttribute(StateAttributes.SEQ) }
        assertTrue(stamped.isNotEmpty())
        stamped.forEach { stored ->
            val number = stored.attributeValue(StateAttributes.SEQ)!!.toLong()
            val expectedPacked = if (number == 1L) "a=1" else "a=${(number + 1) / 2};b=${number / 2}"
            assertEquals(expectedPacked, stored.attributeValue(StateAttributes.PACKED))
        }
        split.handedToApp.filter { it.containsKey(StateAttributes.SEQ) }.forEach { record ->
            val number = record[StateAttributes.SEQ] as Long
            val a = record[StateAttributes.VALUE_PREFIX + "a"].toString().toLong()
            val b = record[StateAttributes.VALUE_PREFIX + "b"]?.toString()?.toLong() ?: 0L
            assertEquals((number + 1) / 2, a)
            assertEquals(number / 2, b)
        }
    }

    @Test
    fun `a native crash log gets no stamp from the current snapshot`() {
        change("a", "x")

        emit(nativeCrash("part-1"))

        val stored = split.stored.single()
        assertFalse(stored.hasAttribute(StateAttributes.SEQ))
        assertFalse(stored.hasAttribute(StateAttributes.PACKED))
        assertEquals(1, split.handedToApp.size)
        assertFalse(split.handedToApp.single().containsKey(StateAttributes.VALUE_PREFIX + "a"))
    }

    @Test
    fun `a native crash log gets the state its dead process recorded once, with the stale states marked`() {
        change("a", "current")
        val dead = StateSnapshot.of(7L, listOf("a" to StateValue("old"), "b" to StateValue("older", generated = true)))
        association.stampNativeCrashOf("part-1", DeadProcessStateStamp(dead, listOf("b")))

        val log = emit(nativeCrash("part-1"))

        val stored = split.stored.single()
        assertEquals(dead.packed, stored.attributeValue(StateAttributes.PACKED))
        assertEquals("7", stored.attributeValue(StateAttributes.SEQ))
        assertEquals("true", stored.attributeValue(StateAttributes.STALE_PREFIX + "b"))
        assertFalse(stored.hasAttribute(StateAttributes.STALE_PREFIX + "a"))
        assertEquals(7L, log.attributes[StateAttributes.SEQ])
        assertEquals("old", log.attributes[StateAttributes.VALUE_PREFIX + "a"])
        assertEquals("older", log.attributes[StateAttributes.VALUE_PREFIX + "b"])
        assertEquals(StateAttributes.VALUE_TYPE_SYSTEM, log.attributes[StateAttributes.VALUE_TYPE_PREFIX + "b"])
        assertEquals(true, log.attributes[StateAttributes.STALE_PREFIX + "b"])

        emit(nativeCrash("part-1"))
        assertFalse(split.stored.last().hasAttribute(StateAttributes.PACKED))
    }

    @Test
    fun `a native crash stamp is used only by the log of its own session part`() {
        val dead = StateSnapshot.of(3L, listOf("a" to StateValue("old")))
        association.stampNativeCrashOf("part-1", DeadProcessStateStamp(dead, emptyList()))

        emit(nativeCrash("part-2"))
        assertFalse(split.stored.single().hasAttribute(StateAttributes.PACKED))

        emit(nativeCrash("part-1"))
        assertEquals("a=old", split.stored.last().attributeValue(StateAttributes.PACKED))
    }

    @Test
    fun `the log about the previous process's exit gets no state stamp`() {
        change("a", "x")

        emit(
            FakeReadWriteLogRecord().apply {
                setStringAttribute(EmbType.System.Exit.key, EmbType.System.Exit.value)
            },
        )

        val stored = split.stored.single()
        assertFalse(stored.hasAttribute(StateAttributes.SEQ))
        assertFalse(stored.hasAttribute(StateAttributes.PACKED))
        assertFalse(split.handedToApp.single().containsKey(StateAttributes.SEQ))
    }

    @Test
    fun `a record that already carries the packed form is left as it is`() {
        change("a", "x")

        val log = emit(
            FakeReadWriteLogRecord().apply {
                setStringAttribute(StateAttributes.PACKED, "preset=1")
            },
        )

        val stored = split.stored.single()
        assertEquals("preset=1", stored.attributeValue(StateAttributes.PACKED))
        assertFalse(stored.hasAttribute(StateAttributes.SEQ))
        assertFalse(log.attributes.containsKey(StateAttributes.SEQ))
        assertFalse(log.attributes.containsKey(StateAttributes.VALUE_PREFIX + "a"))
    }

    @Test
    fun `the observed time is stored only when it differs from the time of the log`() {
        emit(FakeReadWriteLogRecord(timestamp = 100L, observedTimestamp = 250L))
        emit(FakeReadWriteLogRecord(timestamp = 100L, observedTimestamp = 100L))

        assertEquals("250", split.stored[0].attributeValue(StateAttributes.OBSERVED_TIME_UNIX_NANO))
        assertFalse(split.stored[1].hasAttribute(StateAttributes.OBSERVED_TIME_UNIX_NANO))
        assertFalse(split.handedToApp[0].containsKey(StateAttributes.OBSERVED_TIME_UNIX_NANO))
    }

    @Test
    fun `a record made only for the app's receivers is never stored, carries no stamp and none of the log metadata`() {
        change("a", "x")
        val context = fakeOpenTelemetry(OtelSdkMode.REGULAR).context.root().set(APP_RECEIVERS_ONLY_KEY, true)
        val log = FakeReadWriteLogRecord(timestamp = 100L, observedTimestamp = 250L)

        processor(mapOf("session-attr" to "foo")).onEmit(log, context)

        assertTrue(split.stored.isEmpty())
        assertEquals(1, split.handedToApp.size)
        assertEquals(listOf(LogAttributes.LOG_RECORD_UID), log.attributes.keys.toList())
        assertNull(log.attributes["session-attr"])
    }

    private fun association(appReceivesLogs: Boolean) = StateAssociation(
        snapshots = window,
        appReceivesLogs = appReceivesLogs,
        appReceivesSpans = false,
        verbose = false,
    )

    private fun processor(metadata: Map<String, String> = emptyMap()) = EmbraceLogRecordProcessor(
        uuidSource = TestUuidSource(),
        metadataProvider = { metadata },
        logRecordExporter = FakeLogRecordExporter(),
        stateStamper = LogStateStamper(association, split),
        appReceiversExporter = split,
    )

    private fun emit(log: FakeReadWriteLogRecord = FakeReadWriteLogRecord()): FakeReadWriteLogRecord {
        processor().onEmit(log, NoopOpenTelemetry.context.current())
        return log
    }

    private fun nativeCrash(sessionPartId: String) = FakeReadWriteLogRecord().apply {
        setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, sessionPartId)
    }

    private fun change(name: String, value: String, generated: Boolean = false) {
        seq++
        window.add(window.current().with(seq, name, StateValue(value, generated)), seq)
    }
}
