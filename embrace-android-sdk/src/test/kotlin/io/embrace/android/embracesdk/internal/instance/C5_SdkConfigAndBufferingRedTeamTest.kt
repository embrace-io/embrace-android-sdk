// Target path: embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/instance/C5_SdkConfigAndBufferingRedTeamTest.kt
// Run command: ./gradlew :embrace-android-sdk:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.instance.C5_SdkConfigAndBufferingRedTeamTest"
@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.fakeContext
import io.embrace.android.embracesdk.internal.api.delegate.SdkConfigImpl
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.session.UserSessionEventListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class C5_SdkConfigAndBufferingRedTeamTest {

    // Finding 8A (fails at c9e594e9d): setResourceAttribute does not copy mutable List / ByteArray
    @Test
    fun `mutating list or byte array after setResourceAttribute does not alter stored resource attribute`() {
        val otelConfig = ExternalOtelConfig()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sdkConfig = SdkConfigImpl(otelConfig, errorHandler)

        val tags = mutableListOf("a", "b")
        val bytes = byteArrayOf(1, 2, 3)
        sdkConfig.configure {
            otel {
                setResourceAttribute("tags", tags)
                setResourceAttribute("bytes", bytes)
            }
        }

        // Caller mutates after Embrace.start() returns, before lazy OTel SDK initialization reads resourceAction.
        tags.add("mutated")
        bytes[0] = 99

        assertEquals(listOf("a", "b"), otelConfig.getResourceAttributes()["tags"])
        assertArrayEquals(byteArrayOf(1, 2, 3), otelConfig.getResourceAttributes()["bytes"] as ByteArray)
    }

    // Finding 8B (fails at c9e594e9d): removeUserSessionEventListener called while target is still BufferingSdkInstance is dropped
    @Test
    fun `removeUserSessionEventListener before drain is not silently dropped`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val buffer = BufferingSdkInstance({ 0L }, errorHandler)
        val removed = mutableListOf<UserSessionEventListener>()
        val listener = UserSessionEventListener { }
        val target = object : io.embrace.android.embracesdk.api.UserSessionApi by NoopSdkInstance({ 0L }, errorHandler, "") {
            override fun removeUserSessionEventListener(listener: UserSessionEventListener) {
                removed += listener
            }
        }

        // Removal called concurrently while start() is still building/enabling RealSdkInstance (before drain).
        buffer.removeUserSessionEventListener(listener)
        buffer.drainUserSessionListeners(target)

        assertEquals(listOf(listener), removed)
    }

    // Finding 8B (fails at c9e594e9d): disable() before start() leaves preStartOtelConfig open
    @Test
    fun `deprecated otel config calls after disable before start are dropped`() {
        val otelConfig = ExternalOtelConfig()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val buffer = BufferingSdkInstance({ 0L }, errorHandler)
        val holder = SdkStateHolder(
            realSdkInstanceFactory = { _, _ -> null },
            preStart = buffer,
            failed = { NoopSdkInstance({ 0L }, errorHandler, "failed") },
            disabled = { NoopSdkInstance({ 0L }, errorHandler, "disabled") },
            persistedTelemetryDeletion = { null },
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = otelConfig,
        )

        holder.api.disable()
        holder.api.addSpanExporter(FakeSpanExporter())

        assertTrue("Exporter should not be retained after disable()", otelConfig.getSpanExporters().isEmpty())
    }

    // Edge case 1 (C5): start(context) with no config block succeeds
    @Test
    fun `start without config block passes null config to factory`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val receivedConfigs = mutableListOf<(SdkConfig.() -> Unit)?>()
        val holder = SdkStateHolder(
            realSdkInstanceFactory = { _, config ->
                receivedConfigs += config
                null
            },
            preStart = BufferingSdkInstance({ 0L }, errorHandler),
            failed = { NoopSdkInstance({ 0L }, errorHandler, "failed") },
            disabled = { NoopSdkInstance({ 0L }, errorHandler, "disabled") },
            persistedTelemetryDeletion = { null },
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = ExternalOtelConfig(),
        )

        holder.api.start(fakeContext())
        assertEquals(listOf(null), receivedConfigs)
    }

    // Edge case 29 (C5): second start with a different config block is ignored
    @Test
    fun `second start with config block does not run second block`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val blocksRun = mutableListOf<String>()
        val holder = SdkStateHolder(
            realSdkInstanceFactory = { _, config ->
                config?.let { SdkConfigImpl(ExternalOtelConfig(), errorHandler).configure(it) }
                null
            },
            preStart = BufferingSdkInstance({ 0L }, errorHandler),
            failed = { NoopSdkInstance({ 0L }, errorHandler, "failed") },
            disabled = { NoopSdkInstance({ 0L }, errorHandler, "disabled") },
            persistedTelemetryDeletion = { null },
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = ExternalOtelConfig(),
        )

        holder.api.start(fakeContext()) { blocksRun += "first" }
        holder.api.start(fakeContext()) { blocksRun += "second" }

        assertEquals(listOf("first"), blocksRun)
    }

    // Edge case 3 (C5): listener with custom equals deduplicates in UserSessionConfigImpl
    @Test
    fun `distinct listener instances with equal value deduplicate in config DSL`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sdkConfig = SdkConfigImpl(ExternalOtelConfig(), errorHandler)
        data class KeyedListener(val key: String) : UserSessionEventListener {
            override fun onUserSessionEvent(event: io.embrace.android.embracesdk.session.UserSessionEvent) {}
        }

        sdkConfig.configure {
            userSession {
                addListener(KeyedListener("same"))
                addListener(KeyedListener("same"))
            }
        }

        assertEquals(1, sdkConfig.userSessionListeners.size)
    }

    // Edge case 32 (C5): buffered deprecated user session listeners are dropped when start fails or is disabled
    @Test
    fun `buffered deprecated user session listeners are dropped on disabled start`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val buffer = BufferingSdkInstance({ 0L }, errorHandler)
        val drained = mutableListOf<UserSessionListener>()
        val listener = UserSessionListener { }
        buffer.addUserSessionListener(listener)

        val holder = SdkStateHolder(
            realSdkInstanceFactory = { _, _ -> null },
            preStart = buffer,
            failed = { NoopSdkInstance({ 0L }, errorHandler, "failed") },
            disabled = { NoopSdkInstance({ 0L }, errorHandler, "disabled") },
            persistedTelemetryDeletion = { null },
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = ExternalOtelConfig(),
        )
        holder.start(fakeContext())

        val probe = object : io.embrace.android.embracesdk.api.UserSessionApi by NoopSdkInstance({ 0L }, errorHandler, "") {
            @Suppress("OVERRIDE_DEPRECATION")
            override fun addUserSessionListener(listener: UserSessionListener) {
                drained += listener
            }
        }
        buffer.drainUserSessionListeners(probe)
        assertTrue(drained.isEmpty())
    }
}
