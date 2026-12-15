package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.registerNotExportedReceiver
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker

internal class PowerSaveModeReceiver(
    private val errorHandler: ErrorHandler,
    private val powerSaveModeSourceProvider: Provider<PowerSaveModeSource?>,
    private val backgroundWorker: BackgroundWorker,
    private val callback: (powerSaveMode: Boolean) -> Unit,
    private val versionChecker: VersionChecker = BuildVersionChecker,
) : BroadcastReceiver() {

    // avoid synthetic accessors
    val lock = Any()
    var registered = false
    var closed = false

    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                readPowerSaveMode()
            }
        }
    }

    /**
     * Reads the power save mode on the background worker and passes it to the callback, unless [unregister] has run by then.
     */
    fun readPowerSaveMode() {
        backgroundWorker.submit {
            runCatching {
                // read outside the lock, as it is a binder call
                powerSaveModeSourceProvider()?.isPowerSaveMode()?.let { powerSaveMode ->
                    synchronized(lock) {
                        if (!closed) {
                            callback(powerSaveMode)
                        }
                    }
                }
            }
        }
    }

    fun register(context: Context) {
        backgroundWorker.submit {
            EmbTrace.trace("power-service-registration") {
                errorHandler.guardSdkCode(SdkErrorType.RegistrationFail) {
                    if (powerSaveModeSourceProvider() != null) {
                        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                        synchronized(lock) {
                            if (!closed) {
                                context.registerNotExportedReceiver(this, filter, versionChecker)
                                registered = true
                            }
                        }
                    }
                }
            }
        }
    }

    fun unregister(context: Context) {
        synchronized(lock) {
            closed = true
            if (registered) {
                registered = false
                errorHandler.guardSdkCode(SdkErrorType.RegistrationFail) {
                    context.unregisterReceiver(this)
                }
            }
        }
    }
}
