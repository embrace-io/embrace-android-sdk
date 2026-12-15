@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.capture.metadata.MetadataService
import io.embrace.android.embracesdk.internal.logs.LogLimitingService
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.internal.session.SessionPartToken
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.internal.session.attributes
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.semconv.UserAttributes

internal class SessionPartSpanAttrPopulatorImpl(
    private val destination: TelemetryDestination,
    private val startupDurationProvider: () -> Long?,
    private val appVersionStartupCounterProvider: () -> Int?,
    private val logLimitingService: LogLimitingService,
    private val metadataService: MetadataService,
    private val processIdentifier: String,
    private val experimentRecordsProvider: () -> String?,
    private val userIdProvider: () -> String? = { null },
) : SessionPartSpanAttrPopulator {

    override fun populateSessionPartSpanStartAttrs(sessionPart: SessionPartToken, userSession: UserSessionMetadata?) {
        with(destination) {
            addSessionPartAttribute(EmbSessionAttributes.EMB_COLD_START, sessionPart.isColdStart.toString())
            addSessionPartAttribute(EmbSessionAttributes.EMB_STATE, sessionPart.processState.description)
            addSessionPartAttribute(EmbSessionAttributes.EMB_CLEAN_EXIT, false.toString())
            addSessionPartAttribute(EmbSessionAttributes.EMB_TERMINATED, true.toString())
            addSessionPartAttribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, processIdentifier)

            addSessionPartAttribute(EmbSessionAttributes.EMB_SESSION_START_TYPE, sessionPart.startType.value)

            addSessionPartAttribute(EmbSessionAttributes.EMB_SESSION_PART_NUMBER, sessionPart.sessionPartNumber.toString())
            if (userSession != null) {
                addSessionPartAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, sessionPart.sessionPartId)
                addSessionPartAttribute(EmbSessionAttributes.EMB_USER_SESSION_PART_INDEX, sessionPart.userSessionPartIndex.toString())
                userSession.attributes.forEach { (key, value) ->
                    addSessionPartAttribute(key, value.toString())
                }
            } else {
                addSessionPartAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "")
                addSessionPartAttribute(EmbSessionAttributes.EMB_USER_SESSION_ID, "")
            }

            experimentRecordsProvider()?.let { records ->
                addSessionPartAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, records)
            }
            userIdProvider()?.let { userId ->
                addSessionPartAttribute(UserAttributes.USER_ID, userId)
            }
        }
    }

    override fun populateSessionPartSpanEndAttrs(
        endType: LifeEventType?,
        crashId: String?,
        coldStart: Boolean,
        endAttributes: Map<String, String>,
    ) {
        with(destination) {
            addSessionPartAttribute(EmbSessionAttributes.EMB_CLEAN_EXIT, true.toString())
            addSessionPartAttribute(EmbSessionAttributes.EMB_TERMINATED, false.toString())
            crashId?.let {
                addSessionPartAttribute(EmbSessionAttributes.EMB_CRASH_ID, crashId)
            }
            endType?.value?.let {
                addSessionPartAttribute(EmbSessionAttributes.EMB_SESSION_END_TYPE, it)
            }
            if (coldStart) {
                startupDurationProvider()?.let { duration ->
                    addSessionPartAttribute(EmbSessionAttributes.EMB_STARTUP_DURATION, duration.toString())
                }
                appVersionStartupCounterProvider()?.let { counter ->
                    addSessionPartAttribute(EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER, counter.toString())
                }
            }

            val logCount = logLimitingService.getCount(LogSeverity.Error)
            addSessionPartAttribute(EmbSessionAttributes.EMB_ERROR_LOG_COUNT, logCount.toString())

            metadataService.getDiskUsage()?.deviceDiskFree?.let { free ->
                addSessionPartAttribute(EmbSessionAttributes.EMB_DISK_FREE_BYTES, free.toString())
            }

            metadataService.getClockDrift()?.let { drift ->
                drift.networkDriftMillis?.let {
                    addSessionPartAttribute(EmbSessionAttributes.EMB_CLOCK_NETWORK_DRIFT, it.toString())
                }
                drift.gnssDriftMillis?.let {
                    addSessionPartAttribute(EmbSessionAttributes.EMB_CLOCK_GNSS_DRIFT, it.toString())
                }
            }

            endAttributes.forEach { (key, value) ->
                addSessionPartAttribute(key, value)
            }
        }
    }
}
