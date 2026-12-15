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

internal class ReceiverRegistrationTest {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {}
    }

    private val flags = mutableListOf<Int?>()

    private val context = object : ContextWrapper(null) {
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
            flags.add(null)
            return null
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
            this@ReceiverRegistrationTest.flags.add(flags)
            return null
        }
    }

    @Test
    fun `API 33 registers with RECEIVER_NOT_EXPORTED`() {
        context.registerNotExportedReceiver(receiver, IntentFilter()) { it <= Build.VERSION_CODES.TIRAMISU }
        assertEquals(Context.RECEIVER_NOT_EXPORTED, flags.single())
    }

    @Test
    fun `API 32 registers without flags`() {
        context.registerNotExportedReceiver(receiver, IntentFilter()) { it <= Build.VERSION_CODES.S_V2 }
        assertNull(flags.single())
    }
}
