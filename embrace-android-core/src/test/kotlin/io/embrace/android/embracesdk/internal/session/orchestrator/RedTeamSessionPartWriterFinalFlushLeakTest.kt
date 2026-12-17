package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class RedTeamSessionPartWriterFinalFlushLeakTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `an ended part keeps the resource it ended with when the worker runs after the resource changes`() {
        val sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        val clock = FakeClock()
        val executor = BlockingScheduledExecutorService(clock, true)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sessionSpan = FakeEmbraceSdkSpan(name = "emb-session", type = EmbType.Ux.Session).apply { start(clock.now()) }
        var liveAppVersion = "1.0.0"

        val writer = SessionPartWriterImpl(
            sessionsDir = lazy { sessionsDir },
            worker = BackgroundWorker(executor),
            configService = FakeConfigService(
                config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            ),
            uuidSource = TestUuidSource(),
            clock = clock,
            errorHandler = errorHandler,
            resourceSource = object : EnvelopeResourceSource {
                override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = liveAppVersion)
                override fun add(key: String, value: String) = Unit
                override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
            },
            metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "u1") },
            currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan },
            inFlightSpanSource = { listOf(sessionSpan) },
            telemetryService = FakeInternalTelemetryService(),
        )

        writer.onSessionPartStarted(clock.now(), "user-session", "part-1")
        writer.onSessionPartEnded("part-1")

        liveAppVersion = "2.0.0"
        writer.onSessionPartStarted(clock.now(), "user-session", "part-2")
        executor.drainWrites()

        val part1Dir = (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == "part-1" }
        val metadata = File(File(sessionsDir, part1Dir.dirName), "metadata.pb")
            .inputStream()
            .use(SessionMetadata.ADAPTER::decode)
        assertEquals("1.0.0", metadata.resource?.app_version)
    }

    @Test
    fun `an ended part keeps its snapshotted spans when appendSnapshots falls back to a rollup on the worker`() {
        val sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        val clock = FakeClock()
        val executor = BlockingScheduledExecutorService(clock, true)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sessionSpan = FakeEmbraceSdkSpan(name = "emb-session", type = EmbType.Ux.Session).apply { start(clock.now()) }
        val hanging = FakeEmbraceSdkSpan(name = "hanging", fakeClock = clock).apply { start(clock.now()) }

        var failFirstInFlightRead = true
        var inFlight: List<EmbraceSdkSpan> = listOf(sessionSpan, hanging)

        val writer = SessionPartWriterImpl(
            sessionsDir = lazy { sessionsDir },
            worker = BackgroundWorker(executor),
            configService = FakeConfigService(
                config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            ),
            uuidSource = TestUuidSource(),
            clock = clock,
            errorHandler = errorHandler,
            resourceSource = object : EnvelopeResourceSource {
                override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "1.0.0")
                override fun add(key: String, value: String) = Unit
                override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
            },
            metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "u1") },
            currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan },
            inFlightSpanSource = {
                if (failFirstInFlightRead) {
                    failFirstInFlightRead = false
                    error("transient seed failure")
                }
                inFlight
            },
            telemetryService = FakeInternalTelemetryService(),
        )

        // Seed read fails once, leaving SpanSnapshotsWriter.file == null (same condition as a rollup or write recovery).
        writer.onSessionPartStarted(clock.now(), "user-session", "part-1")
        writer.onSpanSnapshotChanged(hanging)
        writer.onSessionPartEnded("part-1")

        // After part-1 ended, mutate the span during part-2 before the worker runs part-1's appendSnapshots.
        hanging.setAttribute("from_part_2", "leaked")
        writer.onSessionPartStarted(clock.now(), "user-session", "part-2")
        executor.drainWrites()

        val part1Dir = (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == "part-1" }
        val snapshots = File(File(sessionsDir, part1Dir.dirName), "span_snapshots.pb")
            .inputStream()
            .use(SpanCollection.ADAPTER::decode)
            .spans
        val hangingProto = snapshots.single { it.name == "hanging" }
        assertNull(hangingProto.attributes.firstOrNull { it.key == "from_part_2" })
    }
}
