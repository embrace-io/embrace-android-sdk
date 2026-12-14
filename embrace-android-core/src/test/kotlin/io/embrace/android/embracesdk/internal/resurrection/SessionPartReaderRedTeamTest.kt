package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/resurrection/SessionPartReaderRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.resurrection.SessionPartReaderRedTeamTest"
 */
internal class SessionPartReaderRedTeamTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var directoryStore: SessionPartDirectoryStore
    private lateinit var writeTracker: SessionPartWriteTracker

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val executor = BlockingScheduledExecutorService(clock, blockingMode = false)
        directoryStore = SessionPartDirectoryStore(lazyOf(sessionsDir), BackgroundWorker(executor), clock, errorHandler)
        writeTracker = SessionPartWriteTracker()
    }

    /**
     * Finding 12 (C2 / F2-9): deliver() catches TimeoutException, InterruptedException, and CancellationException,
     * but not ExecutionException. A failing intake Future escapes deliver(), so the part is never added to `failed`
     * and never deleted even after repeated passes.
     */
    @Test
    fun `an intake future that fails with ExecutionException is deleted after retry instead of retrying forever`() {
        val dir = SessionPartDirectory(clock.now(), "uuid-1", "user-1", "part-1")
        seedPart(dir, processId = "dead-proc")
        var attempts = 0
        val failingIntake = object : IntakeService {
            override fun take(
                intake: Envelope<*>,
                metadata: StoredTelemetryMetadata,
                staleEntry: StoredTelemetryMetadata?,
                onStored: (() -> Unit)?,
            ): Future<IntakeResult> {
                attempts++
                return CompletableFuture<IntakeResult>().apply { completeExceptionally(IllegalStateException("boom")) }
            }

            override fun shutdown() = Unit
        }
        val reader = createReader(failingIntake)

        repeat(3) { reader.readPersistedSessionParts(performingResurrection = true) }

        assertFalse("Failing part should have been deleted instead of retrying forever", File(sessionsDir, dir.dirName).exists())
        assertTrue("Part should not be retried indefinitely", attempts <= 2)
    }

    /**
     * C2 / F2-21: A dead process's directory carrying the same sessionPartId as a live directory being written
     * by this process is still read and delivered because SessionPartWriteTracker keys by SessionPartDirectory.
     */
    @Test
    fun `dead directory sharing a sessionPartId with a live directory is still delivered`() {
        val deadDir = SessionPartDirectory(clock.now() - 1000, "uuid-dead", "user-1", "shared-part-id")
        val liveDir = SessionPartDirectory(clock.now(), "uuid-live", "user-1", "shared-part-id")
        seedPart(deadDir, processId = "dead-proc")
        seedPart(liveDir, processId = "live-proc")
        writeTracker.markWriting(liveDir)

        val deliveredUuids = mutableListOf<String>()
        val recordingIntake = object : IntakeService {
            override fun take(
                intake: Envelope<*>,
                metadata: StoredTelemetryMetadata,
                staleEntry: StoredTelemetryMetadata?,
                onStored: (() -> Unit)?,
            ): Future<IntakeResult> {
                deliveredUuids.add(metadata.uuid)
                onStored?.invoke()
                return CompletableFuture.completedFuture(IntakeResult.Stored)
            }

            override fun shutdown() = Unit
        }

        createReader(recordingIntake).readPersistedSessionParts(performingResurrection = true)

        assertEquals(listOf("uuid-dead"), deliveredUuids)
        assertTrue(File(sessionsDir, liveDir.dirName).exists())
    }

    /**
     * C2 / F2-2: SessionPartDirectory with an underscore in userSessionId or sessionPartId splits into 6 tokens
     * and cannot be parsed back by fromDirName().
     */
    @Test
    fun `directory with underscore in session id round trips through dirName`() {
        val dir = SessionPartDirectory(clock.now(), "uuid-1", "user_1", "part-1")
        assertNotNull("Directory name ${dir.dirName} failed to parse back", SessionPartDirectory.fromDirName(dir.dirName))
    }

    private fun createReader(intakeService: IntakeService): SessionPartReader = SessionPartReader(
        sessionsDir = lazyOf(sessionsDir),
        directoryStore = directoryStore,
        reconstructionService = SessionReconstructionService(lazyOf(sessionsDir), errorHandler),
        intakeService = intakeService,
        writeTracker = writeTracker,
        deadPartResurrector = MultiFileDeadPartResurrector(
            resurrector = SessionPartResurrector(FakeCachedLogEnvelopeStore()),
            nativeCrashServiceProvider = { null },
            restoreDecisionProvider = { null },
        ),
        processIdProvider = { "live-proc" },
        configService = FakeConfigService(config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) })),
        errorHandler = errorHandler,
    )

    private fun seedPart(directory: SessionPartDirectory, processId: String) {
        directoryStore.create(directory).get()
        val target = SessionPartWriteTarget(lazyOf(sessionsDir), clock) { directory }
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata() },
            resourceSource = { EnvelopeResource(appVersion = "1.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(target, errorHandler).write(
            listOf(
                Span(
                    traceId = "trace",
                    spanId = "span-1",
                    name = "emb-session",
                    startTimeNanos = 1_000_000L,
                    endTimeNanos = 2_000_000L,
                    status = Span.Status.Unset,
                    events = emptyList(),
                    attributes = listOf(
                        Attribute("emb.type", "ux.session"),
                        Attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, processId),
                    ),
                    links = emptyList(),
                ),
            ),
        )
    }
}
