package io.embrace.android.embracesdk.benchmark.state

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.benchmark.SimpleSessionFixture
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.DecodedSessionPart
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilder
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalRead
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * Reading one ended part back from disk into the envelope that is delivered, for a part whose states changed a given number of
 * times beside a few other spans. v1 reads the state spans among the part's completed spans; v2 reads the same files plus the
 * journal, builds the change log span from it and adds it to the envelope.
 */
@RunWith(Parameterized::class)
class StatePartReadBenchmarks(
    private val stateCount: Int,
    private val version: StateVersion,
    private val changes: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private lateinit var harness: StateBenchmarkHarness
    private lateinit var sessionsDir: File
    private lateinit var folder: BenchmarkPartFolder
    private lateinit var reader: SessionReconstructionService
    private val changeLogBuilder = StateChangeLogBuilder()
    private var expectedSpanCount = 0

    @Before
    fun setup() {
        sessionsDir = StateBenchmarkSetup.emptySessionsDir("part-read")
        harness = StateBenchmarkHarness(stateCount, version)
        folder = BenchmarkPartFolder(sessionsDir, harness.clock, 0)
        val fixture = SimpleSessionFixture(useKotlinSdk = true)
        val stateSpans = recordStates()

        SessionMetadataWriter(
            target = folder.target,
            metadataSource = { fixture.metadata },
            resourceSource = { fixture.resource },
            envelopeVersion = fixture.envelopeVersion,
            envelopeType = fixture.envelopeType,
            sharedLibSymbolMappingSource = { null },
            errorHandler = harness.errorHandler,
        ).write()
        val completedSpans = fixture.completedSpans + stateSpans + fixture.sessionSpan
        CompletedSpansWriter(folder.target, harness.errorHandler).apply {
            check(write(completedSpans)) { "completed spans not written" }
            close()
        }
        SpanSnapshotsWriter(folder.target, harness.errorHandler).apply {
            check(write(fixture.spanSnapshots)) { "span snapshots not written" }
            close()
        }

        val changeLogSpans = if (version == StateVersion.V2) 1 else 0
        expectedSpanCount = completedSpans.size + changeLogSpans
        reader = SessionReconstructionService(lazy { sessionsDir }, harness.errorHandler, readStateJournals = version == StateVersion.V2)
    }

    @After
    fun teardown() {
        harness.close()
        sessionsDir.deleteRecursively()
    }

    @Test
    fun readEndedPartBack() {
        benchmarkRule.measureRepeated {
            val part = checkNotNull(reader.reconstruct(folder.directory)) { "part did not decode" }
            val envelope = when (version) {
                StateVersion.V1 -> part.envelope
                StateVersion.V2 -> withChangeLog(part)
            }
            runWithMeasurementDisabled { checkSpanCount(envelope) }
        }
    }

    /**
     * Makes the states' changes through the real capture path and returns the spans v1 would persist for them; v2's are in the
     * journal file by then.
     */
    private fun recordStates(): List<Span> = when (version) {
        StateVersion.V1 -> {
            harness.start()
            harness.reportChanges(changes)
            harness.endLastPart()
            harness.telemetry.spanRepository.flushOtelSpans()
        }
        StateVersion.V2 -> {
            val writer = harness.newJournalWriter(folder, BackgroundWorker(InlineScheduledExecutorService()))
            harness.start(writer)
            harness.reportChanges(changes)
            harness.endLastPart()
            writer.close()
            emptyList()
        }
    }

    // as the part reader does before handing a part to delivery
    private fun withChangeLog(part: DecodedSessionPart): Envelope<SessionPartPayload> {
        val contents = (part.stateJournal as StateJournalRead.Read).contents
        val envelope = part.envelope
        val changeLog = checkNotNull(envelope.getSessionPartSpan()?.let { changeLogBuilder.build(contents, it) })
        return envelope.copy(data = envelope.data.copy(spans = envelope.data.spans.orEmpty() + changeLog))
    }

    private fun checkSpanCount(envelope: Envelope<SessionPartPayload>) {
        val observed = envelope.data.spans.orEmpty().size
        check(observed == expectedSpanCount) { "expected $expectedSpanCount spans but read back $observed" }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-states-{1}-{2}-changes")
        fun parameters(): List<Array<Any>> = StateBenchmarkSetup.stateCounts.flatMap { stateCount ->
            StateBenchmarkSetup.versions.flatMap { version ->
                listOf(50, 500).map { changes -> arrayOf<Any>(stateCount, version, changes) }
            }
        }
    }
}
