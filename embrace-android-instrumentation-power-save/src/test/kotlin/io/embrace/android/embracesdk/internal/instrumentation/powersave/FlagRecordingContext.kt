package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import java.util.concurrent.atomic.AtomicInteger

internal class FlagRecordingContext : ContextWrapper(null) {

    val flags = mutableListOf<Int?>()
    val activeReceivers = AtomicInteger()
    var registerFailure: RuntimeException? = null

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? = record(null)

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? =
        record(flags)

    override fun unregisterReceiver(receiver: BroadcastReceiver?) {
        activeReceivers.decrementAndGet()
    }

    private fun record(flags: Int?): Intent? {
        registerFailure?.let { throw it }
        synchronized(this.flags) { this.flags.add(flags) }
        activeReceivers.incrementAndGet()
        return null
    }
}
