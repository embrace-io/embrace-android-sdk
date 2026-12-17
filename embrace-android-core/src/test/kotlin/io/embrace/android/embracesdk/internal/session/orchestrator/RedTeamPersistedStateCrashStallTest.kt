package io.embrace.android.embracesdk.internal.session.orchestrator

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
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.worker.Worker
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

internal class RedTeamPersistedStateCrashStallTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `crash teardown does not stall for the persisted state debounce delay`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val pool = WorkerThreadPoolImpl(errorHandler)
        try {
            val worker = pool.backgroundWorker(Worker.Background.PersistenceWorker)
            val clock = FakeClock()
            val installStateDir = tempFolder.newFolder("install_state")
            val stateStore = FilePersistedSdkStateStore(
                fileSystem = FileSystem.SYSTEM,
                path = installStateDir.toOkioPath() / "persisted_sdk_state.bin",
                worker = worker,
                errorHandler = errorHandler,
                clock = clock,
                uuidSource = TestUuidSource(),
            )

            // First write runs with 0 ms delay; wait for it to finish via a barrier task on the single-threaded worker.
            stateStore.update { userId = "first" }
            worker.submit {}.get(2, TimeUnit.SECONDS)

            val sessionsDir = tempFolder.newFolder("session_parts")
            val sessionSpan = FakeEmbraceSdkSpan(name = "emb-session", type = EmbType.Ux.Session).apply {
                start(clock.now())
            }
            val currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply {
                sessionPartSpan = sessionSpan
            }
            val writer = SessionPartWriterImpl(
                sessionsDir = lazy { sessionsDir },
                worker = worker,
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
                metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "second") },
                currentSessionPartSpan = currentSessionPartSpan,
                inFlightSpanSource = { listOf(sessionSpan) },
                telemetryService = FakeInternalTelemetryService(),
            )

            writer.onSessionPartStarted(clock.now(), "u1", "p1")
            // Drain startup writes so only the delayed state update remains queued on PersistenceWorker.
            worker.submit {}.get(2, TimeUnit.SECONDS)

            // Second update arms the 1000 ms delayed task on the shared PersistenceWorker.
            stateStore.update { userId = "second" }

            // Crash happens immediately after the state update.
            writer.onSessionPartEnded("p1", crashing = true)
            val startNs = System.nanoTime()
            writer.onCrash()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue(
                "SessionPartWriterImpl.onCrash() stalled ${elapsedMs}ms waiting for FilePersistedSdkStateStore's 1000ms delayed write",
                elapsedMs < 500L,
            )
        } finally {
            pool.close()
        }
    }
}
