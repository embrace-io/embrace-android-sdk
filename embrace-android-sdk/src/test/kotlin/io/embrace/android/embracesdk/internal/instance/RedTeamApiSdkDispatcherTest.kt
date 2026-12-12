package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import org.junit.Test

/**
 * Red-team reproduction. Belongs at
 * embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/instance/RedTeamApiSdkDispatcherTest.kt
 */
internal class RedTeamApiSdkDispatcherTest {

    @Test
    fun `F2 logException does not throw into the app when getMessage throws`() {
        val sdk = SdkApiDispatcher(
            recordingSdkApi(mutableListOf()),
            FakeInternalTelemetryService(),
            FakeErrorHandler(throwOnSdkError = false),
            ExternalOtelConfig(),
            onStart = { _, _ -> },
            onDisable = { },
        )
        val hostile = object : RuntimeException() {
            override val message: String get() = error("hostile getMessage")
        }
        @Suppress("DEPRECATION")
        sdk.logException(hostile)
    }
}
