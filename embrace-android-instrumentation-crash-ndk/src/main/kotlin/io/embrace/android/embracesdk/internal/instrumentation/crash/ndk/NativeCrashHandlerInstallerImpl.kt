package io.embrace.android.embracesdk.internal.instrumentation.crash.ndk

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.handler.MainThreadHandler
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.jni.JniDelegate
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import java.io.File

private const val HANDLER_CHECK_DELAY_MS = 5000L

internal class NativeCrashHandlerInstallerImpl(
    private val args: InstrumentationArgs,
    private val sharedObjectLoader: SharedObjectLoader,
    private val delegate: JniDelegate,
    private val mainThreadHandler: MainThreadHandler,
    private val outputDir: Lazy<File>,
    private val reportId: String = args.uuidSource.createUuid(),
    private val devLogging: Boolean = false,
) : NativeCrashHandlerInstaller {

    private val processIdentifier = args.processIdentifier

    private val configService: ConfigService = args.configService
    private val errorHandler: ErrorHandler = args.errorHandler
    private val backgroundWorker: BackgroundWorker =
        args.backgroundWorker(Worker.Background.IoRegWorker)
    private val clock: Clock = args.clock

    private val lock = Any()
    private var disabled = false
    private var signalHandlersInstalled = false

    override fun install() {
        backgroundWorker.submit {
            EmbTrace.trace("install-native-crash-signal-handlers") {
                sharedObjectLoader.loadEmbraceNative()
                startNativeCrashMonitoring()
            }
        }
    }

    private fun startNativeCrashMonitoring() {
        errorHandler.guardSdkCode(SdkErrorType.NativeHandlerInstallFail) {
            if (sharedObjectLoader.loadEmbraceNative()) {
                val markerFilePath = args.crashMarkerFile.absolutePath
                updateSessionIds()
                mainThreadHandler.postAtFrontOfQueue {
                    errorHandler.guardSdkCode(SdkErrorType.NativeHandlerInstallFail) { installSignals(markerFilePath) }
                }
                mainThreadHandler.postDelayed(
                    {
                        errorHandler.guardSdkCode(SdkErrorType.NativeHandlerInstallFail, ::checkSignalHandlersOverwritten)
                    },
                    HANDLER_CHECK_DELAY_MS,
                )
                args.registerSessionPartChangeListener { updateSessionIds() }
            }
        }
    }

    override fun disable() {
        synchronized(lock) {
            disabled = true
            if (signalHandlersInstalled) {
                delegate.disableCrashCapture()
            }
        }
    }

    private fun updateSessionIds() {
        synchronized(lock) {
            if (disabled) {
                return
            }
            val ids = args.activeSessionIds()
            val sessionPartId = sanitizeId(ids.sessionPartId)
            val userSessionId = sanitizeId(ids.userSessionId)
            delegate.onSessionChange(
                sessionPartId,
                userSessionId,
                createNativeReportPath(sessionPartId, userSessionId),
            )
        }
    }

    private fun sanitizeId(sid: String?) =
        if (sid.isNullOrBlank()) {
            MISSING_ID
        } else {
            sid
        }

    private fun checkSignalHandlersOverwritten() {
        synchronized(lock) {
            val detectionEnabled = configService.config.autoDataCapture.thirdPartySigHandlerDetectionEnabled
            if (!disabled && signalHandlersInstalled && detectionEnabled) {
                val culprit = delegate.checkForOverwrittenHandlers()
                if (culprit != null) {
                    if (shouldIgnoreOverriddenHandler(culprit)) {
                        return
                    }
                    delegate.reinstallSignalHandlers()
                }
            }
        }
    }

    /**
     * Contains a list of SO files which are known to install signal handlers that do not
     * interfere with crash detection. This list will probably expand over time.
     *
     * @param culprit the culprit SO file as identified by dladdr
     * @return true if we can safely ignore
     */
    private fun shouldIgnoreOverriddenHandler(culprit: String): Boolean {
        val allowList = listOf("libwebviewchromium.so")
        return allowList.any(culprit::contains)
    }

    private fun installSignals(markerFilePath: String) {
        synchronized(lock) {
            if (disabled) {
                return
            }
            EmbTrace.trace("native-install-handlers") {
                delegate.installSignalHandlers(
                    markerFilePath,
                    reportId,
                    devLogging,
                )
            }
            signalHandlersInstalled = true
        }
    }

    private fun createNativeReportPath(sanitizedSessionPartId: String, sanitizedUserSessionId: String): String {
        val metadata = StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = sanitizedSessionPartId,
            processIdentifier = processIdentifier,
            envelopeType = SupportedEnvelopeType.Crash,
            payloadType = PayloadType.NativeCrash,
            userSessionId = sanitizedUserSessionId,
            sessionPartId = sanitizedSessionPartId,
        )
        return File(outputDir.value, metadata.filename).absolutePath
    }

    internal companion object {
        /**
         * Written in place of a missing session ID in the IDs handed to the native layer and in the crash report's file name.
         */
        const val MISSING_ID: String = "null"
    }
}
