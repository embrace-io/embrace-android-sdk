package io.embrace.android.embracesdk.internal.startup

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.startup.InitializationProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.Embrace
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.lifecycle.ProcessLifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

@RunWith(AndroidJUnit4::class)
internal class StartupInitializersTest {

    private val application = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `removing the start initializer from the manifest keeps the lifecycle one and leaves the SDK stopped`() {
        // this module's test manifest opts out in the way that STARTUP.md tells apps to
        val initializers = application.packageManager.getProviderInfo(
            ComponentName(application, InitializationProvider::class.java),
            PackageManager.GET_META_DATA,
        ).metaData.keySet()
        assertTrue(ProcessLifecycleInitializer::class.java.name in initializers)
        assertFalse(SdkStartInitializer::class.java.name in initializers)
        assertFalse(Embrace.isStarted)
    }

    @Test
    fun `an activity launched before anything observes the process is found at SDK start`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val monitor = ProcessLifecycle.attachAtSdkStart(application, application)
        assertEquals(ProcessState.Foreground, monitor.state)
        assertTrue(monitor.activitySeen)
        controller.pause().stop()
    }

    @Test
    fun `attaching again keeps the monitor`() {
        assertSame(ProcessLifecycle.attach(application), ProcessLifecycle.attach(application))
    }
}
