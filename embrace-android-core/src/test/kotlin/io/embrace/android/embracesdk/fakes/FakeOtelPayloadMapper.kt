package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.envelope.session.OtelPayloadMapper
import io.embrace.android.embracesdk.internal.payload.Span

class FakeOtelPayloadMapper : OtelPayloadMapper {

    var recordCalled: Boolean = false
    var recordFailure: Throwable? = null
    var snapshotFailure: Throwable? = null

    override fun snapshotSpans(): List<Span> {
        snapshotFailure?.let { throw it }
        return emptyList()
    }

    override fun record() {
        recordCalled = true
        recordFailure?.let { throw it }
    }
}
