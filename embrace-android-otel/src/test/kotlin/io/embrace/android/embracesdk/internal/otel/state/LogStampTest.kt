package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeStateSnapshots
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class LogStampTest {

    private val snapshot = FakeStateSnapshots.snapshotOf(
        12,
        "network" to StateValue.of("wifi", generated = false),
        "screen" to StateValue.of("unknown", generated = true),
    )

    @Test
    fun `the stored copy leaves out what an app wrote under the stem only where state is journaled`() {
        val key = StateAttributes.STEM + "value.network"

        assertTrue(stamp(snapshot).leavesOut(key))
        assertTrue(stamp(StateSnapshot.EMPTY).leavesOut(key))
        assertFalse(stamp(snapshot = null).leavesOut(key))
        assertFalse(stamp(snapshot).leavesOut("emb.state.network"))
    }

    @Test
    fun `the stored copy always leaves out an app's value for when the log was logged`() {
        assertTrue(stamp(snapshot = null).leavesOut(StateAttributes.OBSERVED_TIME))
        assertTrue(stamp(snapshot).leavesOut(StateAttributes.OBSERVED_TIME))
    }

    @Test
    fun `the stored copy gets the number as text and every value in one attribute`() {
        val added = mutableListOf<Attribute>()

        stamp(snapshot, observedTimeNanos = "5").addTo(added)

        assertEquals(
            listOf(
                Attribute(StateAttributes.OBSERVED_TIME, "5"),
                Attribute(StateAttributes.SEQUENCE, "12"),
                Attribute(StateAttributes.PACKED, "network=wifi;screen~unknown"),
            ),
            added,
        )
    }

    @Test
    fun `the record gets the number as a whole number and each value with a generated value's type`() {
        val record = FakeReadWriteLogRecord().apply { setStringAttribute("own", "attribute") }

        stamp(snapshot, stampRecord = true).stamp(record, record.attributes)

        assertEquals(
            mapOf(
                "own" to "attribute",
                StateAttributes.SEQUENCE to 12L,
                StateAttributes.VALUE_PREFIX + "network" to "wifi",
                StateAttributes.VALUE_TYPE_PREFIX + "screen" to "system",
                StateAttributes.VALUE_PREFIX + "screen" to "unknown",
            ),
            record.attributes,
        )
    }

    @Test
    fun `record attributes are ordered seq then stale flags then each value preceded by its type`() {
        val record = FakeReadWriteLogRecord().apply { setStringAttribute("own", "attribute") }

        stamp(snapshot, staleNames = setOf("screen"), stampRecord = true).stamp(record, record.attributes)

        assertEquals(
            listOf(
                "own",
                StateAttributes.SEQUENCE,
                StateAttributes.STALE_PREFIX + "screen",
                StateAttributes.VALUE_PREFIX + "network",
                StateAttributes.VALUE_TYPE_PREFIX + "screen",
                StateAttributes.VALUE_PREFIX + "screen",
            ),
            record.attributes.keys.toList(),
        )
        assertEquals(true, record.attributes[StateAttributes.STALE_PREFIX + "screen"])
    }

    @Test
    fun `the record never gets the packed form`() {
        val record = FakeReadWriteLogRecord()

        stamp(snapshot, stampRecord = true).stamp(record, record.attributes)

        assertFalse(record.attributes.containsKey(StateAttributes.PACKED))
    }

    @Test
    fun `what an app wrote under the stem is removed from the record and the sdk's own value stands`() {
        val record = FakeReadWriteLogRecord().apply {
            setStringAttribute(StateAttributes.VALUE_PREFIX + "network", "forged")
            setStringAttribute(StateAttributes.STEM + "anything", "forged")
            setStringAttribute(StateAttributes.PACKED, "forged")
            setStringAttribute("emb.state.network", "kept")
        }

        stamp(snapshot, stampRecord = true).stamp(record, record.attributes)

        assertEquals("wifi", record.attributes[StateAttributes.VALUE_PREFIX + "network"])
        assertFalse(record.attributes.containsKey(StateAttributes.STEM + "anything"))
        assertFalse(record.attributes.containsKey(StateAttributes.PACKED))
        assertEquals("kept", record.attributes["emb.state.network"])
    }

    @Test
    fun `what an app wrote under the stem is removed even while no state has a value yet`() {
        val record = FakeReadWriteLogRecord().apply { setStringAttribute(StateAttributes.STEM + "anything", "forged") }

        stamp(StateSnapshot.EMPTY, stampRecord = true).stamp(record, record.attributes)

        assertTrue(record.attributes.isEmpty())
    }

    @Test
    fun `the record is left as it is where nothing of the app's receives logs`() {
        val record = FakeReadWriteLogRecord().apply { setStringAttribute(StateAttributes.STEM + "anything", "app") }

        stamp(snapshot, stampRecord = false).stamp(record, record.attributes)

        assertEquals(mapOf<String, Any>(StateAttributes.STEM + "anything" to "app"), record.attributes)
    }

    @Test
    fun `a private record is not given the plain form`() {
        val record = FakeReadWriteLogRecord().apply { setStringAttribute(PrivateSpan.key, PrivateSpan.value) }

        stamp(snapshot, stampRecord = true).stamp(record, record.attributes)

        assertEquals(mapOf<String, Any>(PrivateSpan.key to PrivateSpan.value), record.attributes)
    }

    private fun stamp(
        snapshot: StateSnapshot?,
        observedTimeNanos: String? = null,
        staleNames: Set<String> = emptySet(),
        stampRecord: Boolean = false,
    ) = LogStamp(
        observedTimeNanos = observedTimeNanos,
        snapshot = snapshot,
        staleNames = staleNames,
        stampRecord = stampRecord,
    )
}
