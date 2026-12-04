package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import java.util.concurrent.ConcurrentLinkedQueue

class FakeNativeCrashService : NativeCrashService {

    val nativeCrashesSent = ConcurrentLinkedQueue<Pair<NativeCrashData, Map<String, String>>>()
    val nativeCrashMetadataSent = mutableListOf<Map<String, String>>()
    val deadProcessStatesSent = mutableListOf<DeadProcessStateStamp?>()
    private val nativeCrashDataBlobs = mutableListOf<Pair<NativeCrashData, Map<String, String>>>()

    override fun getNativeCrashes(): List<NativeCrashData> = nativeCrashDataBlobs.map { it.first }

    override fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        deadProcessState: DeadProcessStateStamp?,
    ) {
        nativeCrashesSent.add(Pair(nativeCrash, metadata.mapKeys { it.value } + userSessionProperties))
        synchronized(deadProcessStatesSent) {
            nativeCrashMetadataSent.add(metadata)
            deadProcessStatesSent.add(deadProcessState)
        }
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
