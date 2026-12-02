package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class SessionPartResurrectorStateJournalTest {

    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var resurrector: SessionPartResurrector

    @Before
    fun setUp() {
        nativeCrashService = FakeNativeCrashService()
        resurrector = SessionPartResurrector(FakeCachedLogEnvelopeStore())
    }

    @Test
    fun `running spans that started below the top sequence get it as their end sequence`() {
        val resurrected = checkNotNull(resurrect(deadPart(), journal(highestSeq = 5)))

        assertEquals("5", endSeqOf(resurrected, "session"))
        assertEquals("5", endSeqOf(resurrected, "started-at-3"))
        assertNull(endSeqOf(resurrected, "started-at-5"))
        assertNull(endSeqOf(resurrected, "ended"))
    }

    @Test
    fun `a journal topping out at zero adds no end sequence`() {
        val resurrected = checkNotNull(resurrect(deadPart(), journal(highestSeq = 0)))
        assertTrue(resurrected.data.spans.orEmpty().none { it.attributes?.findAttributeValue(END_SEQ) != null })
    }

    @Test
    fun `an unusable journal adds no end sequence`() {
        val resurrected = checkNotNull(resurrect(deadPart(), stateJournal = null))
        assertTrue(resurrected.data.spans.orEmpty().none { it.attributes?.findAttributeValue(END_SEQ) != null })
    }

    @Test
    fun `the crash stamp comes from the dead part's journal`() {
        nativeCrashService.addNativeCrashData(crash)
        resurrect(deadPart(), journal(highestSeq = 5))

        val stamp = checkNotNull(nativeCrashService.stateStampsSent.single())
        assertEquals(5L, stamp.snapshot.seq)
        assertEquals(listOf(StateEntry("network", "cell", false)), stamp.snapshot.entries)
    }

    @Test
    fun `an unusable journal sends the crash without a stamp`() {
        nativeCrashService.addNativeCrashData(crash)
        resurrect(deadPart(), stateJournal = null)

        assertEquals(listOf(null), nativeCrashService.stateStampsSent)
    }

    @Test
    fun `a part without a session span still sends its stamped crash`() {
        nativeCrashService.addNativeCrashData(crash)
        val noSessionSpan = deadPart().let { part ->
            part.copy(data = part.data.copy(spanSnapshots = part.data.spanSnapshots?.filterNot { it.name == "session" }))
        }

        val resurrected = deadPartResurrector(readsStateJournals = true).resurrect(
            deadPart = noSessionSpan,
            directory = directory,
            processIdentifier = PROCESS_ID,
            isLastPartOfUserSession = true,
            lastWrittenMs = null,
            stateJournal = journal(highestSeq = 5),
        )

        assertNull(resurrected)
        assertEquals(listOf(crash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(5L, nativeCrashService.stateStampsSent.single()?.snapshot?.seq)
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
    }

    @Test
    fun `with journals off a part without a session span leaves its crash alone`() {
        nativeCrashService.addNativeCrashData(crash)
        val noSessionSpan = deadPart().let { part ->
            part.copy(data = part.data.copy(spanSnapshots = part.data.spanSnapshots?.filterNot { it.name == "session" }))
        }

        val resurrected = deadPartResurrector(readsStateJournals = false).resurrect(
            deadPart = noSessionSpan,
            directory = directory,
            processIdentifier = PROCESS_ID,
            isLastPartOfUserSession = true,
            lastWrittenMs = null,
        )

        assertNull(resurrected)
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(listOf(crash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `a crash whose send throws leaves no state behind for a later log`() {
        val throwing = object : NativeCrashService {
            override fun getNativeCrashes(): List<NativeCrashData> = listOf(crash)
            override fun sendNativeCrash(
                nativeCrash: NativeCrashData,
                userSessionProperties: Map<String, String>,
                metadata: Map<String, String>,
                stateStamp: StateLogStamp?,
            ) = error("send failed")
            override fun deleteAllNativeCrashes() = Unit
            override fun deleteNativeCrash(nativeCrash: NativeCrashData) = Unit
        }

        runCatching {
            resurrector.resurrect(
                deadPart = deadPart(),
                processIdentifier = PROCESS_ID,
                nativeCrashService = throwing,
                nativeCrashProvider = { crash },
                onNativeCrashProcessed = {},
                userSessionTerminationReason = null,
                isBackgroundOnly = false,
                stateJournal = journal(highestSeq = 5),
            )
        }

        // the stamp only ever travels as an argument, so a second send with none carries none
        resurrector.resurrect(
            deadPart = deadPart(),
            processIdentifier = PROCESS_ID,
            nativeCrashService = nativeCrashService,
            nativeCrashProvider = { crash },
            onNativeCrashProcessed = {},
            userSessionTerminationReason = null,
            isBackgroundOnly = false,
        )
        assertEquals(listOf(null), nativeCrashService.stateStampsSent)
    }

    private fun resurrect(deadPart: Envelope<SessionPartPayload>, stateJournal: StateJournalContents?) =
        resurrector.resurrect(
            deadPart = deadPart,
            processIdentifier = PROCESS_ID,
            nativeCrashService = nativeCrashService,
            nativeCrashProvider = { id -> nativeCrashService.getNativeCrashes().firstOrNull { it.sessionPartId == id } },
            onNativeCrashProcessed = nativeCrashService::deleteNativeCrash,
            userSessionTerminationReason = null,
            isBackgroundOnly = false,
            stateJournal = stateJournal,
        )

    private fun deadPartResurrector(readsStateJournals: Boolean) = MultiFileDeadPartResurrector(
        resurrector = resurrector,
        nativeCrashServiceProvider = { nativeCrashService },
        restoreDecisionProvider = { null as UserSessionRestoreDecision? },
        readsStateJournals = readsStateJournals,
    )

    private fun endSeqOf(envelope: Envelope<SessionPartPayload>, name: String): String? =
        envelope.data.spans.orEmpty().single { it.name == name }.attributes?.findAttributeValue(END_SEQ)

    private companion object {
        const val PART_ID = "0123456789ABCDEF0123456789ABCDEF"
        const val PROCESS_ID = "a1b2c3d4"
        const val END_SEQ = "emb.app.state.end_seq"
        const val START_NANOS = 1_700_000_000_000_000_000L

        val directory = SessionPartDirectory(
            timestamp = 1_700_000_000_000L,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = PART_ID,
        )

        val crash = NativeCrashData(
            nativeCrashId = "crash-id",
            sessionPartId = PART_ID,
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            timestamp = 1_700_000_000_000L,
            crash = "crash",
            symbols = null,
        )

        fun span(name: String, spanId: String, type: String, ended: Boolean, startSeq: Long?, extra: List<Attribute> = emptyList()) = Span(
            traceId = "11111111111111111111111111111111",
            spanId = spanId,
            name = name,
            startTimeNanos = START_NANOS,
            endTimeNanos = if (ended) START_NANOS + 1 else null,
            status = Span.Status.UNSET,
            attributes = listOfNotNull(
                Attribute("emb.type", type),
                startSeq?.let { Attribute("emb.app.state.seq", it.toString()) },
            ) + extra,
        )

        fun deadPart() = Envelope(
            resource = EnvelopeResource(),
            metadata = EnvelopeMetadata(),
            data = SessionPartPayload(
                spans = listOf(span("ended", "aaaaaaaaaaaaaaa4", "perf", ended = true, startSeq = 1)),
                spanSnapshots = listOf(
                    span(
                        "session",
                        "aaaaaaaaaaaaaaa1",
                        "ux.session",
                        ended = false,
                        startSeq = null,
                        extra = listOf(Attribute("emb.session_part_id", PART_ID), Attribute("emb.process_identifier", PROCESS_ID)),
                    ),
                    span("started-at-3", "aaaaaaaaaaaaaaa2", "perf", ended = false, startSeq = 3),
                    span("started-at-5", "aaaaaaaaaaaaaaa3", "perf", ended = false, startSeq = 5),
                ),
            ),
        )

        fun journal(highestSeq: Long) = StateJournalContents(
            opening = StateJournalRecord.Opening(
                "test-process",
                0,
                1_700_000_000_000L,
                listOf(StateEntry("network", "wifi", false)),
                emptyMap(),
            ),
            changes = if (highestSeq > 0) {
                listOf(StateJournalRecord.Change(highestSeq, 1_700_000_000_001L, "network", "cell", false, emptyMap()))
            } else {
                emptyList()
            },
            limits = emptyList(),
            close = null,
            showsStop = false,
            readFailed = false,
        )
    }
}
