package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.StateStamp
import java.util.concurrent.ConcurrentLinkedQueue

class FakeNativeCrashService : NativeCrashService {

    val nativeCrashesSent = ConcurrentLinkedQueue<Pair<NativeCrashData, Map<String, String>>>()
    private val nativeCrashDataBlobs = mutableListOf<Pair<NativeCrashData, Map<String, String>>>()

    /** The state handed over with each crash sent, in order. */
    val statesSent: MutableList<StateStamp?> = mutableListOf()

    /** If set, every send throws this after it is recorded. */
    var sendFailure: Throwable? = null

    override fun getNativeCrashes(): List<NativeCrashData> = nativeCrashDataBlobs.map { it.first }

    override fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        state: StateStamp?,
    ) {
        nativeCrashesSent.add(Pair(nativeCrash, metadata.mapKeys { it.value } + userSessionProperties))
        statesSent.add(state)
        sendFailure?.let { throw it }
    }

    override fun deleteAllNativeCrashes() {
        nativeCrashDataBlobs.clear()
    }

    override fun deleteNativeCrash(nativeCrash: NativeCrashData) {
        nativeCrashDataBlobs.removeAll { it.first == nativeCrash }
    }

    fun addNativeCrashData(nativeCrashData: NativeCrashData, metadata: Map<String, String> = emptyMap()) {
        nativeCrashDataBlobs.add(Pair(nativeCrashData, metadata))
    }
}
