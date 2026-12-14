@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.redteam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Red-team device test for C14 cases 24 and 28. It settles the platform premise of the finding "the SDK never learns
 * the connectivity at launch on Android 13": whether a receiver registered with RECEIVER_NOT_EXPORTED is handed the
 * sticky CONNECTIVITY_ACTION broadcast on registration, as a receiver registered without flags is.
 *
 * Expected on an API 33 device or emulator with any network: `unflagged` passes, `not exported` fails.
 * Expected on API 34 and later: both pass.
 *
 * Belongs in embrace-android-sdk/src/androidTest/kotlin/io/embrace/android/embracesdk/redteam/.
 * Run on an API 33 emulator: ./gradlew :embrace-android-sdk:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=io.embrace.android.embracesdk.redteam.NotExportedStickyBroadcastTest
 */
@RunWith(AndroidJUnit4::class)
internal class NotExportedStickyBroadcastTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun receivesStickyOnRegistration(flags: Int?): Boolean {
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                latch.countDown()
            }
        }
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
        if (flags == null) {
            context.registerReceiver(receiver, filter)
        } else {
            context.registerReceiver(receiver, filter, flags)
        }
        return try {
            latch.await(5, TimeUnit.SECONDS)
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun unflaggedReceiverGetsTheStickyConnectivityBroadcast() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        assertTrue(receivesStickyOnRegistration(null))
    }

    @Test
    fun notExportedReceiverGetsTheStickyConnectivityBroadcast() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        assertTrue(receivesStickyOnRegistration(Context.RECEIVER_NOT_EXPORTED))
    }
}
