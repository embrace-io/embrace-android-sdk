package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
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
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class RedTeamSessionPartReaderTimedOutNativeCrashTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `native crash is still sent when a timed-out dead part intake finishes storing before the next pass`() {
        val sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        val clock = FakeClock()
        val executor = BlockingScheduledExecutorService(clock, true)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, BackgroundWorker(executor), clock, errorHandler)
        val nativeCrashService = FakeNativeCrashService()

        val partDir = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        directoryStore.create(partDir)
        executor.runCurrentlyBlocked()

        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { partDir }
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata(userId = "fake-user") },
            resourceSource = { EnvelopeResource(appVersion = "1.0.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(target, errorHandler).write(
            listOf(
                Span(
                    traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
                    spanId = "aaaaaaaaaaaaaaa1",
                    name = "emb-session",
                    startTimeNanos = 1726739283136000000L,
                    endTimeNanos = 1726739284136000000L,
                    status = Span.Status.Unset,
                    events = emptyList(),
                    attributes = listOf(
                        Attribute(key = "emb.type", data = "ux.session"),
                        Attribute(key = EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, data = "dddddddddddddddddddddddddddddddd"),
                        Attribute(key = EmbSessionAttributes.EMB_SESSION_PART_ID, data = partDir.sessionPartId),
                    ),
                    links = emptyList(),
                ),
            ),
        )

        val crash = NativeCrashData(
            nativeCrashId = "crash-${partDir.sessionPartId}",
            sessionPartId = partDir.sessionPartId,
            userSessionId = partDir.userSessionId,
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            crash = "native-crash-blob",
            symbols = null,
        )
        nativeCrashService.addNativeCrashData(crash)

        var pendingOnStored: (() -> Unit)? = null
        var completed = false
        val slowIntake = object : IntakeService {
            override fun shutdown() {}
            override fun take(
                intake: Envelope<*>,
                metadata: StoredTelemetryMetadata,
                staleEntry: StoredTelemetryMetadata?,
                onStored: (() -> Unit)?,
            ): Future<IntakeResult> {
                pendingOnStored = onStored
                return object : Future<IntakeResult> {
                    override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
                    override fun isCancelled(): Boolean = false
                    override fun isDone(): Boolean = completed
                    override fun get(): IntakeResult = error("must wait with timeout")
                    override fun get(timeout: Long, unit: TimeUnit): IntakeResult {
                        if (!completed) {
                            throw TimeoutException("slow intake")
                        }
                        return IntakeResult.Stored
                    }
                }
            }
        }

        val reader = SessionPartReader(
            sessionsDir = lazy { sessionsDir },
            directoryStore = directoryStore,
            reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler),
            intakeService = slowIntake,
            writeTracker = SessionPartWriteTracker(),
            deadPartResurrector = MultiFileDeadPartResurrector(
                resurrector = SessionPartResurrector(FakeCachedLogEnvelopeStore()),
                nativeCrashServiceProvider = { nativeCrashService },
                restoreDecisionProvider = { null },
            ),
            processIdProvider = { "cccccccccccccccccccccccccccccccc" },
            configService = FakeConfigService(
                config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            ),
            errorHandler = errorHandler,
        )

        // Pass 1: intake times out; part stays on disk and native crash is deferred into PendingIntake.afterStored.
        reader.readPersistedSessionParts(performingResurrection = true)
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())

        // DataPersistenceWorker finishes storing the part between passes, running onStored -> directoryStore.delete(partDir).
        pendingOnStored?.invoke()
        completed = true

        // Pass 2: incomplete.keys.retainAll(storedSet) drops PendingIntake without invoking afterStored.
        reader.readPersistedSessionParts()

        assertEquals(1, nativeCrashService.nativeCrashesSent.size)
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
    }
}
