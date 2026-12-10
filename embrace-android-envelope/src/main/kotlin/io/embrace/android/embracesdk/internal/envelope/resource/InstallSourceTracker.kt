package io.embrace.android.embracesdk.internal.envelope.resource

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker

/**
 * Holds the app's [InstallSource], read once on the background worker.
 */
class InstallSourceTracker(
    private val reader: () -> InstallSource,
    private val backgroundWorker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
) {

    /**
     * The install source, or null until it has been read or if reading it failed.
     */
    @Volatile
    var installSource: InstallSource? = null
        private set

    /**
     * Reads the install source on the background worker, then invokes [onRetrieved]. Call once.
     */
    fun startAsyncRetrieval(onRetrieved: () -> Unit) {
        backgroundWorker.submit {
            errorHandler.guardSdkCode(SdkErrorType.InstallSourceCaptureFail) {
                installSource = reader()
                onRetrieved()
            }
        }
    }
}
