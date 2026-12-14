package io.embrace.android.embracesdk.internal.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class RedTeamReceiverRegistrationTest {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {}
    }

    // C14 Case 23: API 33 uses RECEIVER_NOT_EXPORTED; API 32 uses two-arg overload
    @Test
    fun `API 33 registers with RECEIVER_NOT_EXPORTED and API 32 registers without flags`() {
        val flags = mutableListOf<Int?>()
        val ctx = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                flags.add(null)
                return null
            }

            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flagsArg: Int): Intent? {
                flags.add(flagsArg)
                return null
            }
        }
        val filter = IntentFilter("test.action")

        ctx.registerNotExportedReceiver(receiver, filter) { minSdk -> minSdk <= Build.VERSION_CODES.TIRAMISU }
        ctx.registerNotExportedReceiver(receiver, filter) { minSdk -> minSdk <= Build.VERSION_CODES.S_V2 }

        assertEquals(Context.RECEIVER_NOT_EXPORTED, flags[0])
        assertNull(flags[1])
    }
}
