package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.instrumentation.startup.StartupService
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot

class FakeStartupService : StartupService {

    var sdkStartupDurationImpl: Long? = null
    var processState: ProcessState? = null
    var threadName: String? = null
    var appVersionStartupCounterImpl: Int? = null
    var sdkInitSpanRecordedCount: Int = 0
    var attributesProvider: (() -> Map<String, Any>)? = null

    override fun setSdkStartupInfo(
        startTimeMs: Long,
        endTimeMs: Long,
        endState: ProcessState,
        threadName: String,
        sessionIds: SessionIdsSnapshot?,
        attributesProvider: (() -> Map<String, Any>)?,
    ) {
        sdkStartupDurationImpl = endTimeMs - startTimeMs
        this.processState = endState
        this.threadName = threadName
        this.attributesProvider = attributesProvider
    }

    override fun recordSdkInitSpan() {
        sdkInitSpanRecordedCount++
    }

    override fun getSdkStartupDuration(): Long? {
        return sdkStartupDurationImpl
    }

    override fun getSdkInitStartMs(): Long? {
        TODO("Not yet implemented")
    }

    override fun getSdkInitEndMs(): Long? {
        TODO("Not yet implemented")
    }

    override fun getInitThreadName(): String? = threadName

    override fun getAppVersionStartupCounter(): Int? = appVersionStartupCounterImpl

    override fun getSdkInitAttributes(): Map<String, Any> = attributesProvider?.invoke() ?: emptyMap()
}
