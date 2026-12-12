@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.session

import android.app.Application
import android.content.Context
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.session.lifecycle.createLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertNull
import org.junit.Test

internal class RedTeamLifecycleStartTest {

    @Test
    fun `F14 creating the default lifecycle tracker does not ask for the ActivityManager on the start thread`() {
        // getRunningAppProcesses is a binder call on the ActivityManager, so asking for the service is its first step
        var askedOnThread: Thread? = null
        val application = object : Application() {
            override fun getSystemService(name: String): Any? {
                if (name == Context.ACTIVITY_SERVICE) {
                    askedOnThread = Thread.currentThread()
                }
                return null
            }
        }

        createLifecycleTracker(
            configService = FakeConfigService(config = EmbraceConfig()),
            eventBus = EventBus(FakeErrorHandler()),
            startupContext = application,
            errorHandler = FakeErrorHandler(),
        )

        assertNull("ActivityManager was requested on ${askedOnThread?.name}", askedOnThread)
    }
}
