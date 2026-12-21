package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.blockMainThread
import io.embrace.android.embracesdk.testframework.persistedSessionParts
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ThreadBlockageJvmCrashTest(
    persistenceMode: PersistenceMode,
    otelSdkMode: OtelSdkMode,
) {

    private lateinit var payloadStorageService: FakePayloadStorageService

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(
        otelSdkMode,
        persistenceMode,
        lifecycleTrackerMode = LifecycleTrackerMode.ANDROIDX,
    ) {
        EmbraceSetupInterface(
            fakeStorageLayer = true,
            workersToFake = listOf(Worker.Background.ThreadBlockageWatchdogWorker, Worker.Background.PersistenceWorker),
            threadBlockageWatchdogThread = Thread.currentThread(),
        ).apply {
            getFakeErrorHandler().throwOnSdkError = false
            payloadStorageService = checkNotNull(fakePayloadStorageService)
        }
    }

    @Test
    fun `a thread blockage in progress during a crash is recorded as a completed span`() {
        var crashTimeMs = 0L
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    testRule.blockMainThread(samples = 30)
                    crashTimeMs = clock.now()
                    simulateJvmUncaughtException(RuntimeException("Boom!"))
                }
            },
            assertAction = {
                val crashedPart = payloadStorageService.persistedSessionParts().single {
                    it.getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID) != null
                }
                val blockage = crashedPart.data.spans.orEmpty()
                    .single { it.hasEmbraceAttribute(EmbType.Performance.ThreadBlockage) }
                assertEquals(crashTimeMs.millisToNanos(), blockage.endTimeNanos)
                assertEquals(Span.Status.Unset, blockage.status)
                assertEquals(30, blockage.events?.size)
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
