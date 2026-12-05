package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import java.util.concurrent.ConcurrentLinkedQueue

class FakeNativeCrashService : NativeCrashService {

    val nativeCrashesSent = ConcurrentLinkedQueue<Pair<NativeCrashData, Map<String, String>>>()
    val sentMetadata = ConcurrentLinkedQueue<Map<String, String>>()
    val sentStateStamps = ConcurrentLinkedQueue<DeadProcessStamp>()
    private val nativeCrashDataBlobs = mutableListOf<Pair<NativeCrashData, Map<String, String>>>()

    override fun getNativeCrashes(): List<NativeCrashData> = nativeCrashDataBlobs.map { it.first }

    override fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        stateStamp: DeadProcessStamp?,
    ) {
        nativeCrashesSent.add(Pair(nativeCrash, metadata.mapKeys { it.value } + userSessionProperties))
        sentMetadata.add(metadata)
        sentStateStamps.add(stateStamp ?: DeadProcessStamp.NO_VALUES)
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
