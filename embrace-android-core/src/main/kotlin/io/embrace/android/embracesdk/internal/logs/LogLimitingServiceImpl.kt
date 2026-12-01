package io.embrace.android.embracesdk.internal.logs

import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.config.ConfigService

class LogLimitingServiceImpl(
    configService: ConfigService,
) : LogLimitingService {
    private val cfg = configService.config.log
    private val logCounters = mapOf(
        LogSeverity.Info to LogCounter(cfg::infoLimit),
        LogSeverity.Warning to LogCounter(cfg::warnLimit),
        LogSeverity.Error to LogCounter(cfg::errorLimit),
    )

    override fun getCount(logSeverity: LogSeverity): Int = logCounters.getValue(logSeverity).getCount()

    override fun addIfAllowed(logSeverity: LogSeverity): Boolean = logCounters.getValue(logSeverity).addIfAllowed()

    override fun onPostSessionChange() {
        logCounters.forEach { it.value.clear() }
    }
}
