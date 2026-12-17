package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistryImpl
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Target path:
 * embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/api/delegate/RedTeamViewTrackingApiDelegateTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-sdk:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.api.delegate.RedTeamViewTrackingApiDelegateTest"
 */
internal class RedTeamViewTrackingApiDelegateTest {

    @Test
    fun `startView and endView return false when ViewDataSource is not registered`() {
        val registry = InstrumentationRegistryImpl(FakeErrorHandler())
        val delegate = ViewTrackingApiDelegate(registry)

        assertFalse(delegate.startView("Home"))
        assertFalse(delegate.endView("Home"))
    }
}
