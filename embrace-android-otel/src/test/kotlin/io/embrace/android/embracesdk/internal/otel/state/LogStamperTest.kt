package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeStateSnapshots
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class LogStamperTest {

    private val clock = FakeClock(currentTime = HANDLED_AT_MS)
    private val contexts = SdkLogContexts()
    private val appContext: Context = rootContext()
    private val snapshots = FakeStateSnapshots(
        FakeStateSnapshots.snapshotOf(
            4,
            "network" to StateValue.of("wifi", generated = false),
            "screen" to StateValue.of("unknown", generated = true),
        ),
    )

    @Test
    fun `an sdk log with no time given gets nothing where state is not journaled`() {
        val record = FakeReadWriteLogRecord(timestamp = 10, observedTimestamp = 10)

        assertNull(notJournaled().stampFor(record, contexts.contextFor(givenTime = false, aboutProcess = null)))
    }

    @Test
    fun `an sdk log with a supplied time reports its logging moment from its observed time`() {
        val record = FakeReadWriteLogRecord(timestamp = 10, observedTimestamp = 77)

        val added = notJournaled().stampFor(record, contexts.contextFor(givenTime = true, aboutProcess = null)).added()

        assertEquals(listOf(Attribute(StateAttributes.OBSERVED_TIME, "77")), added)
    }

    @Test
    fun `an sdk log given zero as its time still says when it was logged`() {
        val record = FakeReadWriteLogRecord(timestamp = null, observedTimestamp = 77)

        val added = notJournaled().stampFor(record, contexts.contextFor(givenTime = true, aboutProcess = null)).added()

        assertEquals(listOf(Attribute(StateAttributes.OBSERVED_TIME, "77")), added)
    }

    @Test
    fun `an app record with its time set says when the sdk handled it`() {
        val record = FakeReadWriteLogRecord(timestamp = 10, observedTimestamp = 3)

        val added = notJournaled().stampFor(record, appContext).added()

        assertEquals(listOf(Attribute(StateAttributes.OBSERVED_TIME, "${HANDLED_AT_MS}000000")), added)
    }

    @Test
    fun `an app record with no time set gets nothing`() {
        val stamper = notJournaled()

        assertNull(stamper.stampFor(FakeReadWriteLogRecord(timestamp = null), appContext))
        assertNull(stamper.stampFor(FakeReadWriteLogRecord(timestamp = 0), appContext))
    }

    @Test
    fun `what an app wrote under the logging-moment key is left out of the stored copy`() {
        val record = FakeReadWriteLogRecord(timestamp = null).apply {
            setStringAttribute(StateAttributes.OBSERVED_TIME, "1")
        }

        val stamp = checkNotNull(notJournaled().stampFor(record, appContext))

        assertTrue(stamp.leavesOut(StateAttributes.OBSERVED_TIME))
        assertTrue(stamp.added().isEmpty())
    }

    @Test
    fun `a log's stamp has the values current when the log is handled`() {
        val record = FakeReadWriteLogRecord(timestamp = null)

        val added = journaled().stampFor(record, contexts.contextFor(givenTime = false, aboutProcess = null)).added()

        assertEquals(
            listOf(
                Attribute(StateAttributes.SEQUENCE, "4"),
                Attribute(StateAttributes.PACKED, "network=wifi;screen~unknown"),
            ),
            added,
        )
    }

    @Test
    fun `an app record is stamped as an sdk log is`() {
        val added = journaled().stampFor(FakeReadWriteLogRecord(timestamp = null), appContext).added()

        assertEquals(
            listOf(
                Attribute(StateAttributes.SEQUENCE, "4"),
                Attribute(StateAttributes.PACKED, "network=wifi;screen~unknown"),
            ),
            added,
        )
    }

    @Test
    fun `a dead-process log uses the recovered stamp and ignores the live snapshot`() {
        val left = DeadProcessStamp.of(
            sequence = 9,
            values = mapOf("network" to StateValue.of("none", generated = false)),
            staleNames = setOf("network"),
        )
        val record = FakeReadWriteLogRecord(timestamp = 10, observedTimestamp = 77)

        val added = journaled().stampFor(record, contexts.contextFor(givenTime = true, aboutProcess = left)).added()

        assertEquals(
            listOf(
                Attribute(StateAttributes.OBSERVED_TIME, "77"),
                Attribute(StateAttributes.SEQUENCE, "9"),
                Attribute(StateAttributes.STALE_PREFIX + "network", "true"),
                Attribute(StateAttributes.PACKED, "network=none"),
            ),
            added,
        )
    }

    @Test
    fun `a log concerning a dead process that left nothing carries no values`() {
        val record = FakeReadWriteLogRecord(timestamp = null)
        val context = contexts.contextFor(givenTime = false, aboutProcess = DeadProcessStamp.NO_VALUES)

        val stamp = journaled().stampFor(record, context)

        assertNotNull(stamp)
        assertTrue(stamp.added().isEmpty())
    }

    @Test
    fun `no stamp attributes are produced while the snapshot is still empty`() {
        snapshots.snapshot = FakeStateSnapshots.snapshotOf(0)

        val stamp = journaled().stampFor(FakeReadWriteLogRecord(timestamp = null), appContext)

        assertTrue(stamp.added().isEmpty())
    }

    private fun notJournaled() = LogStamper(clock = clock, stateSnapshots = null, stampRecords = false)

    private fun journaled() = LogStamper(clock = clock, stateSnapshots = snapshots, stampRecords = false)

    private fun LogStamper.stampFor(record: ReadWriteLogRecord, context: Context): LogStamp? =
        stampFor(record, record.attributes, context)

    private fun LogStamp?.added(): List<Attribute> = mutableListOf<Attribute>().also { checkNotNull(this).addTo(it) }

    private companion object {
        const val HANDLED_AT_MS = 5_000L
    }
}
