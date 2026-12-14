package io.embrace.android.embracesdk.internal.envelope.session

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeOtelPayloadMapper
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartSnapshotType
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class SessionPartPayloadSourceImplTest {

    private lateinit var impl: SessionPartPayloadSourceImpl
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private lateinit var spanRepository: SpanRepository
    private lateinit var activeSpan: FakeEmbraceSdkSpan
    private val cacheSpan = Span(name = "cache-span")

    @Before
    fun setUp() {
        currentSessionPartSpan = FakeCurrentSessionPartSpan().apply {
            initializeService(1000L)
        }
        activeSpan = FakeEmbraceSdkSpan.started()
        spanRepository = SpanRepository(FakeErrorHandler()).apply {
            storeCompletedOtelSpans(listOf(cacheSpan))
        }
        spanRepository.trackStartedEmbraceSpan(checkNotNull(currentSessionPartSpan.sessionPartSpan))
        spanRepository.trackStartedEmbraceSpan(activeSpan)
        impl = SessionPartPayloadSourceImpl(
            mapOf("armeabi-v7a" to "my-symbols"),
            currentSessionPartSpan,
            spanRepository,
            FakeOtelPayloadMapper(),
            FakeProcessStateTracker(),
            FakeClock(),
            FakeErrorHandler(),
        )
    }

    @Test
    fun `session crash`() {
        val payload = impl.getSessionPartPayload(SessionPartSnapshotType.JvmCrash, false)
        assertPayloadPopulated(payload = payload, hasSessionSnapshot = false, hasNonSessionSnapshots = false)
        assertNotNull(payload.spans?.single())
    }

    @Test
    fun `session cache`() {
        val payload = impl.getSessionPartPayload(SessionPartSnapshotType.PeriodicCache, false)
        assertPayloadPopulated(payload = payload, hasSessionSnapshot = true, hasNonSessionSnapshots = true)
        val span = checkNotNull(payload.spans?.single())
        assertEquals("cache-span", span.name)
    }

    @Test
    fun `a span that fails to snapshot does not drop the session part span from a cached payload`() {
        val failingSpan = FakeEmbraceSdkSpan.started().apply {
            snapshotFailure = OutOfMemoryError()
        }
        spanRepository.trackStartedEmbraceSpan(failingSpan)
        val payload = impl.getSessionPartPayload(SessionPartSnapshotType.PeriodicCache, false)
        assertPayloadPopulated(payload = payload, hasSessionSnapshot = true, hasNonSessionSnapshots = true)
    }

    @Test
    fun `session lifecycle change`() {
        val payload = impl.getSessionPartPayload(SessionPartSnapshotType.NormalEnd, true)
        assertPayloadPopulated(payload = payload, hasSessionSnapshot = false, hasNonSessionSnapshots = true)
        assertNotNull(payload.spans?.single())
    }

    @Test
    fun `timed out spans are failed when the session part ends regardless of app state`() {
        val clock = FakeClock()
        val timedOutSpan = FakeEmbraceSdkSpan(autoTerminationMode = AutoTerminationMode.Timeout(1000L)).apply {
            start(clock.now())
        }
        val repository = SpanRepository(FakeErrorHandler()).apply {
            trackStartedEmbraceSpan(checkNotNull(currentSessionPartSpan.sessionPartSpan))
            trackStartedEmbraceSpan(timedOutSpan)
        }
        val source = SessionPartPayloadSourceImpl(
            null,
            currentSessionPartSpan,
            repository,
            FakeOtelPayloadMapper(),
            FakeProcessStateTracker(),
            clock,
            FakeErrorHandler(),
        )

        clock.tick(2000L)
        source.getSessionPartPayload(SessionPartSnapshotType.NormalEnd, true)

        assertFalse(timedOutSpan.isRecording)
        assertEquals(ErrorCodeAttribute.Failure, timedOutSpan.errorCode)
    }

    @Test
    fun `ending a session part without a payload applies the same side effects`() {
        val endingSpan = checkNotNull(currentSessionPartSpan.sessionPartSpan)
        impl.endSessionPart(SessionPartSnapshotType.NormalEnd, true)
        assertFalse(endingSpan.isRecording)
        assertNotEquals(endingSpan, currentSessionPartSpan.sessionPartSpan)
    }

    @Test
    fun `ending a session part without a payload does not snapshot in flight spans`() {
        impl.endSessionPart(SessionPartSnapshotType.NormalEnd, true)
        assertEquals(0, activeSpan.snapshotCount)
    }

    @Test
    fun `building a session part payload does snapshot in flight spans`() {
        impl.getSessionPartPayload(SessionPartSnapshotType.NormalEnd, true)
        assertEquals(1, activeSpan.snapshotCount)
    }

    @Test
    fun `timed out spans are failed when the session part ends without a payload`() {
        val clock = FakeClock()
        val timedOutSpan = FakeEmbraceSdkSpan(autoTerminationMode = AutoTerminationMode.Timeout(1000L)).apply {
            start(clock.now())
        }
        val repository = SpanRepository(FakeErrorHandler()).apply {
            trackStartedEmbraceSpan(checkNotNull(currentSessionPartSpan.sessionPartSpan))
            trackStartedEmbraceSpan(timedOutSpan)
        }
        val source = SessionPartPayloadSourceImpl(
            null,
            currentSessionPartSpan,
            repository,
            FakeOtelPayloadMapper(),
            FakeProcessStateTracker(),
            clock,
            FakeErrorHandler(),
        )

        clock.tick(2000L)
        source.endSessionPart(SessionPartSnapshotType.NormalEnd, true)

        assertFalse(timedOutSpan.isRecording)
        assertEquals(ErrorCodeAttribute.Failure, timedOutSpan.errorCode)
    }

    @Test
    fun `spans are auto terminated when a session part ends in the background without a payload`() {
        val terminatedSpan = FakeEmbraceSdkSpan(autoTerminationMode = AutoTerminationMode.OnBackground).apply {
            start(0L)
        }
        val repository = SpanRepository(FakeErrorHandler()).apply {
            trackStartedEmbraceSpan(checkNotNull(currentSessionPartSpan.sessionPartSpan))
            trackStartedEmbraceSpan(terminatedSpan)
        }
        val source = SessionPartPayloadSourceImpl(
            null,
            currentSessionPartSpan,
            repository,
            FakeOtelPayloadMapper(),
            FakeProcessStateTracker(ProcessState.Background),
            FakeClock(),
            FakeErrorHandler(),
        )
        source.endSessionPart(SessionPartSnapshotType.NormalEnd, true)
        assertFalse(terminatedSpan.isRecording)
    }

    @Test
    fun `a crash that ends without a payload still ends the session part`() {
        val endingSpan = checkNotNull(currentSessionPartSpan.sessionPartSpan)
        impl.endSessionPart(SessionPartSnapshotType.JvmCrash, false, crashId = "crash-id")
        assertNull(currentSessionPartSpan.sessionPartSpan)
        assertFalse(endingSpan.isRecording)
        assertEquals(ErrorCodeAttribute.Failure, endingSpan.errorCode)
    }

    @Test
    fun `pending telemetry is recorded when a session part ends without a payload`() {
        val otelPayloadMapper = FakeOtelPayloadMapper()
        val source = SessionPartPayloadSourceImpl(
            null,
            currentSessionPartSpan,
            spanRepository,
            otelPayloadMapper,
            FakeProcessStateTracker(),
            FakeClock(),
            FakeErrorHandler(),
        )
        source.endSessionPart(SessionPartSnapshotType.NormalEnd, true)
        assertTrue(otelPayloadMapper.recordCalled)
    }

    @Test
    fun `a payload mapper that fails to record still ends the session part with its spans`() {
        val endingSpan = checkNotNull(currentSessionPartSpan.sessionPartSpan)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val source = createSourceWithMapper(
            FakeOtelPayloadMapper().apply { recordFailure = OutOfMemoryError() },
            errorHandler,
        )
        val payload = source.getSessionPartPayload(SessionPartSnapshotType.NormalEnd, true)
        assertFalse(endingSpan.isRecording)
        assertNotNull(payload.spans?.single())
        assertEquals(listOf(SdkErrorType.SafeDataCaptureFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `a payload mapper that fails to snapshot does not drop completed spans from a cached payload`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val source = createSourceWithMapper(
            FakeOtelPayloadMapper().apply { snapshotFailure = OutOfMemoryError() },
            errorHandler,
        )
        val payload = source.getSessionPartPayload(SessionPartSnapshotType.PeriodicCache, false)
        assertEquals(listOf("cache-span"), payload.spans?.map { it.name })
        assertEquals(listOf(SdkErrorType.SafeDataCaptureFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    private fun createSourceWithMapper(
        otelPayloadMapper: FakeOtelPayloadMapper,
        errorHandler: FakeErrorHandler,
    ) = SessionPartPayloadSourceImpl(
        mapOf("armeabi-v7a" to "my-symbols"),
        currentSessionPartSpan,
        spanRepository,
        otelPayloadMapper,
        FakeProcessStateTracker(),
        FakeClock(),
        errorHandler,
    )

    private fun assertPayloadPopulated(
        payload: SessionPartPayload,
        hasSessionSnapshot: Boolean,
        hasNonSessionSnapshots: Boolean,
    ) {
        assertEquals(mapOf("armeabi-v7a" to "my-symbols"), payload.sharedLibSymbolMapping)
        val snapshots = checkNotNull(payload.spanSnapshots)
        if (hasSessionSnapshot) {
            assertNotNull(snapshots.single { it.hasEmbraceAttribute(EmbType.Ux.Session) })
        } else {
            assertEquals(0, snapshots.filter { it.hasEmbraceAttribute(EmbType.Ux.Session) }.size)
        }

        if (hasNonSessionSnapshots) {
            assertNotNull(snapshots.single { !it.hasEmbraceAttribute(EmbType.Ux.Session) })
        } else {
            assertNull(snapshots.singleOrNull { !it.hasEmbraceAttribute(EmbType.Ux.Session) })
        }
    }
}
