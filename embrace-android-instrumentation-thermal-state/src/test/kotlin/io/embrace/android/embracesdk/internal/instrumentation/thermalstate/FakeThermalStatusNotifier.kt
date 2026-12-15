package io.embrace.android.embracesdk.internal.instrumentation.thermalstate

import android.os.PowerManager
import java.util.concurrent.Executor

internal class FakeThermalStatusNotifier : ThermalStatusNotifier {

    val addedListeners = mutableListOf<PowerManager.OnThermalStatusChangedListener>()
    val addedExecutors = mutableListOf<Executor>()
    val removedListeners = mutableListOf<PowerManager.OnThermalStatusChangedListener>()

    override fun addThermalStatusListener(executor: Executor, listener: PowerManager.OnThermalStatusChangedListener) {
        addedListeners.add(listener)
        addedExecutors.add(executor)
    }

    override fun removeThermalStatusListener(listener: PowerManager.OnThermalStatusChangedListener) {
        removedListeners.add(listener)
    }
}
