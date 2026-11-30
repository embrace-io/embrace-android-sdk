package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamps
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class LogStateStamperTest {

    private val deadProcessStamps = DeadProcessStateStamps()
    private var snapshot = StateSnapshot.EMPTY
    private val snapshots = object : StateSnapshotSource {
        override fun current(): StateSnapshot = snapshot
        override fun at(timeMs: Long): StateSnapshot = snapshot
        override fun numbered(sequence: Long): StateSnapshot? = snapshot.takeIf { it.sequence == sequence }
    }
    private val twoStates = StateSnapshot.EMPTY
        .with(StateKeys("network"), -1, StateValue("wifi"), 1, 10)
        .with(StateKeys("screen"), -1, StateValue("Home", generated = true), 2, 11)

    @Test
    fun `while no state has had a value there is nothing to stamp with`() {
        assertNull(stamper().stampFor(mapOf("emb.type" to "sys.log")))
    }

    @Test
    fun `the persisted copy gets a packed attribute plus a sequence attribute`() {
        snapshot = twoStates
        val stamper = stamper()
        val payloadOnly = ArrayList<Attribute>()
        stamper.addPackedForm(checkNotNull(stamper.stampFor(mapOf("emb.type" to "sys.log"))), payloadOnly)

        assertEquals(
            listOf(Attribute("emb.app.state.packed", "network=wifi;screen~Home"), Attribute("emb.app.state.seq", "2")),
            payloadOnly,
        )
    }

    @Test
    fun `the live record gets per-state attributes and app-set keys under the reserved prefix are blanked`() {
        snapshot = twoStates
        val stamper = stamper()
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("emb.app.state.value.network", "forged")
            setStringAttribute("emb.app.state.made-up", "forged")
            setStringAttribute("mine", "kept")
        }
        stamper.addPlainForm(stamper.stampFor(log.attributes), log)

        assertEquals(
            mapOf(
                "emb.app.state.value.network" to "wifi",
                "emb.app.state.made-up" to "",
                "mine" to "kept",
                "emb.app.state.seq" to 2L,
                "emb.app.state.value.screen" to "Home",
                "emb.app.state.value_type.screen" to "system",
            ),
            log.attributes,
        )
    }

    @Test
    fun `the live record is untouched without app log receivers`() {
        snapshot = twoStates
        val stamper = stamper(hasLogReceivers = false)
        val log = FakeReadWriteLogRecord().apply { setStringAttribute("emb.app.state.made-up", "left alone") }
        stamper.addPlainForm(stamper.stampFor(log.attributes), log)

        assertEquals(mapOf<String, Any>("emb.app.state.made-up" to "left alone"), log.attributes)
    }

    @Test
    fun `a native crash's record takes what was left for its own part, once, and never this process's values`() {
        snapshot = twoStates
        deadProcessStamps.put("part-1", DeadProcessStateStamp(listOf("network"), listOf(StateValue("none")), 7, setOf("network")))
        val stamper = stamper()
        val crash = mapOf("emb.type" to "sys.android.native_crash", "emb.session_part_id" to "part-1")

        // a crash that names another part finds nothing, and takes nothing away
        assertNull(stamper.stampFor(crash + ("emb.session_part_id" to "part-2")))

        val payloadOnly = ArrayList<Attribute>()
        val stamp = checkNotNull(stamper.stampFor(crash))
        stamper.addPackedForm(stamp, payloadOnly)
        assertEquals(
            listOf(
                Attribute("emb.app.state.packed", "network=none"),
                Attribute("emb.app.state.seq", "7"),
                Attribute("emb.app.state.stale.network", "true"),
            ),
            payloadOnly,
        )
        val log = FakeReadWriteLogRecord()
        stamper.addPlainForm(stamp, log)
        assertEquals(
            mapOf("emb.app.state.seq" to 7L, "emb.app.state.value.network" to "none", "emb.app.state.stale.network" to true),
            log.attributes,
        )

        // a second record that names the same part finds it gone
        assertNull(stamper.stampFor(crash))
    }

    @Test
    fun `the record of why an earlier process exited takes no values at all`() {
        snapshot = twoStates
        assertNull(stamper().stampFor(mapOf("emb.type" to "sys.exit")))
    }

    private fun stamper(hasLogReceivers: Boolean = true) = LogStateStamper(snapshots, deadProcessStamps, hasLogReceivers)
}
