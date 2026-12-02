package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import java.util.concurrent.ConcurrentLinkedQueue

class FakeNativeCrashService : NativeCrashService {

    val nativeCrashesSent = ConcurrentLinkedQueue<Pair<NativeCrashData, Map<String, String>>>()
    val stateStampsSent: MutableList<StateLogStamp?> = mutableListOf()
    private val nativeCrashDataBlobs = mutableListOf<Pair<NativeCrashData, Map<String, String>>>()

    override fun getNativeCrashes(): List<NativeCrashData> = nativeCrashDataBlobs.map { it.first }

    override fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        stateStamp: StateLogStamp?,
    ) {
        nativeCrashesSent.add(Pair(nativeCrash, metadata.mapKeys { it.value } + userSessionProperties))
        stateStampsSent.add(stateStamp)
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
