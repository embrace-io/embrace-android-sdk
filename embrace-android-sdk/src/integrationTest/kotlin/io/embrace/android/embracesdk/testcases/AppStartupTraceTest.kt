@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.testcases

import android.os.Build
import io.embrace.android.embracesdk.assertions.assertError
import io.embrace.android.embracesdk.assertions.assertSdkInitSectionDurationsRecorded
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.fakes.FakeActivity
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.FakeSplashScreenActivity
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.startup.MAX_COLD_STARTUP_INIT_GAP_MS
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.toEmbracePayload
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface.Companion.ACTIVITY_GAP
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface.Companion.LIFECYCLE_EVENT_GAP
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface.Companion.POST_ACTIVITY_ACTION_DWELL
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.persistedSessionParts
import io.opentelemetry.kotlin.aliases.OtelJavaSpanData
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import java.util.zip.GZIPInputStream

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStartupTraceTest(
    private val persistenceMode: PersistenceMode,
    private val otelSdkMode: OtelSdkMode,
) {
    private lateinit var payloadStorageService: FakePayloadStorageService

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode, persistenceMode) {
        EmbraceSetupInterface(
            fakeStorageLayer = true,
            simulatedSdkInt = Build.VERSION_CODES.LOLLIPOP,
            workersToFake = listOf(
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.PeriodicCacheWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).blockingMode = false
        }.also {
            payloadStorageService = checkNotNull(it.fakePayloadStorageService)
        }
    }

    private val testSerializer = TestPlatformSerializer()

    @Test
    fun `startup spans recorded in foreground session when background activity is enabled`() {
        var sdkStartTimeMs: Long? = null
        var activityInitStartMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                sdkStartTimeMs = clock.now()
                val customStartTimeMs = clock.tick()
                val customEndTimeMs = clock.tick(95L)
                embrace.addStartupTraceChildSpan("custom-span", customStartTimeMs, customEndTimeMs)
                embrace.addStartupTraceChildSpan(
                    name = "custom-span-with-stuff",
                    startTimeMs = customStartTimeMs,
                    endTimeMs = customEndTimeMs,
                    errorCode = ErrorCode.Failure,
                ) {
                    setAttribute("custom", "attribute")
                    addEvent("custom-event", customEndTimeMs, mapOf("custom" to "attribute"))
                }
                embrace.addStartupTraceAttribute("custom-attribute", "yes")
                clock.tick(55)
                activityInitStartMs = clock.now()
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(7, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals("yes", coldAppStartupRootSpan().attributes.toEmbracePayload().findAttributeValue("custom-attribute"))
                    with(embraceInitSpan().attributes.toEmbracePayload()) {
                        assertEquals("1", findAttributeValue(EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER))
                        assertSdkInitSectionDurationsRecorded()
                    }
                    with(initGapSpan()) {
                        assertEquals(sdkStartTimeMs, startEpochNanos.nanosToMillis())
                        assertEquals(activityInitStartMs, endEpochNanos.nanosToMillis())
                    }
                    assertNotNull(getSpan("custom-span"))
                    with(getSpan("custom-span-with-stuff")) {
                        val attributesList = attributes.toEmbracePayload()
                        assertEquals("attribute", attributesList.findAttributeValue("custom"))
                        assertEquals(true, attributesList.hasEmbraceAttribute(ErrorCodeAttribute.Failure))
                        assertNotNull(events?.single())
                        assertEquals("ERROR", status.statusCode.name)
                    }
                    assertNotNull(activityInitSpan())
                    assertNotNull(activityResumeSpan())
                }
            }
        )
    }

    @Test
    fun `cold startup root span has an empty part id with background activity disabled`() {
        testRule.runTest(
            testCaseAction = {
                simulateOpeningActivities(addStartupActivity = false, startInBackground = true)
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                // the root starts when the first activity is created, before the first part exists
                val attrs = checkNotNull(session.findSpanByName("emb-app-startup-cold").attributes)
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(session.getUserSessionId(), attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `cold startup root span carries the background part ids with background activity enabled`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            testCaseAction = {
                simulateOpeningActivities(addStartupActivity = false, startInBackground = true)
            },
            assertAction = {
                val background = getSingleSessionEnvelope(ProcessState.Background)
                val foreground = getSingleSessionEnvelope(ProcessState.Foreground)
                val attrs = checkNotNull(foreground.findSpanByName("emb-app-startup-cold").attributes)
                assertEquals(background.getSessionPartId(), attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(background.getUserSessionId(), attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `warm startup root span of a late launch carries the background-only part ids with background activity enabled`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            testCaseAction = {
                clock.tick(6_000L)
                testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).runCurrentlyBlocked()
                clock.tick(60_000L)
                simulateOpeningActivities(addStartupActivity = false, startInBackground = true)
            },
            assertAction = {
                val backgroundOnly = getSingleSessionEnvelope(ProcessState.Background)
                val foreground = getSingleSessionEnvelope(ProcessState.Foreground)
                assertNotEquals(backgroundOnly.getUserSessionId(), foreground.getUserSessionId())
                val attrs = checkNotNull(foreground.findSpanByName("emb-app-startup-warm").attributes)
                assertEquals(backgroundOnly.getSessionPartId(), attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(backgroundOnly.getUserSessionId(), attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `warm startup root span of a late launch carries the background-only user session id with background activity disabled`() {
        var windowUserSessionId = ""
        testRule.runTest(
            testCaseAction = {
                windowUserSessionId = checkNotNull(embrace.currentUserSessionId)
                clock.tick(6_000L)
                testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).runCurrentlyBlocked()
                clock.tick(60_000L)
                simulateOpeningActivities(addStartupActivity = false, startInBackground = true)
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertNotEquals(windowUserSessionId, session.getUserSessionId())
                val attrs = checkNotNull(session.findSpanByName("emb-app-startup-warm").attributes)
                assertEquals("", attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(windowUserSessionId, attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `exception recorded in a startup child span action is exported as an exception event`() {
        var eventTimeMs = 0L
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                val startTimeMs = clock.tick()
                eventTimeMs = clock.tick(95L)
                embrace.addStartupTraceChildSpan("custom-span-with-exception", startTimeMs, eventTimeMs) {
                    recordException(IllegalStateException("boom"), mapOf("key" to "value"))
                }
                clock.tick(55)
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(6, EmbType.Performance.Default).associateBy { it.name }) {
                    val event = getSpan("custom-span-with-exception").events.single()
                    assertEquals("exception", event.name)
                    assertEquals(eventTimeMs, event.epochNanos.nanosToMillis())
                    with(event.attributes.toEmbracePayload()) {
                        assertEquals("value", findAttributeValue("key"))
                        assertEquals("java.lang.IllegalStateException", findAttributeValue(ExceptionAttributes.EXCEPTION_TYPE))
                        assertEquals("boom", findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
                    }
                }
            }
        )
    }

    @Test
    fun `cold startup manually ended`() {
        val appLoadingWait = 2400L
        var traceEndTimeMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true,
                    endStartupWithAppReady = true
                )
            ),
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
                traceEndTimeMs = clock.tick(appLoadingWait)
                embrace.appReady()
            },
            otelExportAssertion = {
                with(awaitSpansWithType(6, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals(traceEndTimeMs, coldAppStartupRootSpan().endEpochNanos.nanosToMillis())
                    with(appReadySpan()) {
                        assertEquals(activityResumeSpan().endEpochNanos, startEpochNanos)
                        assertEquals(traceEndTimeMs, endEpochNanos.nanosToMillis())
                    }
                }
            }
        )
    }

    @Test
    fun `warm startup`() {
        var startupActivityInitMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                val initGap = MAX_COLD_STARTUP_INIT_GAP_MS + 1
                clock.tick(initGap)
                startupActivityInitMs = clock.now()
                simulateOpeningActivities(
                    addStartupActivity = false
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(3, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals(startupActivityInitMs, warmAppStartupRootSpan().startEpochNanos.nanosToMillis())
                    assertEquals(startupActivityInitMs, activityInitSpan().startEpochNanos.nanosToMillis())
                    assertNotNull(activityResumeSpan())
                }
            }
        )
    }

    @Test
    fun `cold startup with long splash screen`() {
        var sdkStartTimeMs: Long? = null
        var firstActivityInitMs: Long? = null
        var startupActivityInitMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                val splashScreenDwellTime = 5000L
                sdkStartTimeMs = clock.now()
                firstActivityInitMs = clock.tick()
                startupActivityInitMs = clock.now() + (3 * LIFECYCLE_EVENT_GAP) + POST_ACTIVITY_ACTION_DWELL +
                    ACTIVITY_GAP + splashScreenDwellTime
                simulateOpeningActivities(
                    addStartupActivity = false,
                    activitiesAndActions = listOf(
                        Robolectric.buildActivity(FakeSplashScreenActivity::class.java) to {
                            clock.tick(
                                splashScreenDwellTime
                            )
                        },
                        Robolectric.buildActivity(FakeActivity::class.java) to {},
                    )
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(5, EmbType.Performance.Default).associateBy { it.name }) {
                    assertNotNull(coldAppStartupRootSpan())
                    assertNotNull(embraceInitSpan())
                    with(initGapSpan()) {
                        assertEquals(sdkStartTimeMs, startEpochNanos.nanosToMillis())
                        assertEquals(firstActivityInitMs, endEpochNanos.nanosToMillis())
                    }
                    assertEquals(startupActivityInitMs, activityInitSpan().startEpochNanos.nanosToMillis())
                    assertNotNull(activityResumeSpan())
                }
            }
        )
    }

    @Test
    fun `warm startup with long splash screen`() {
        var firstActivityInitMs: Long? = null
        var startupActivityInitMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                val initGap = MAX_COLD_STARTUP_INIT_GAP_MS + 1
                val splashScreenDwellTime = 5000L
                firstActivityInitMs = clock.tick(initGap)
                startupActivityInitMs = clock.now() + (3 * LIFECYCLE_EVENT_GAP) + POST_ACTIVITY_ACTION_DWELL +
                    ACTIVITY_GAP + splashScreenDwellTime
                simulateOpeningActivities(
                    addStartupActivity = false,
                    activitiesAndActions = listOf(
                        Robolectric.buildActivity(FakeSplashScreenActivity::class.java) to {
                            clock.tick(
                                splashScreenDwellTime
                            )
                        },
                        Robolectric.buildActivity(FakeActivity::class.java) to {},
                    )
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(3, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals(firstActivityInitMs, warmAppStartupRootSpan().startEpochNanos.nanosToMillis())
                    assertEquals(startupActivityInitMs, activityInitSpan().startEpochNanos.nanosToMillis())
                    assertNotNull(activityResumeSpan())
                }
            }
        )
    }

    @Test
    fun `applicationInitStart changes start time in L if applicationInitEnd also called`() {
        var applicationStartTimeMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            preSdkStartAction = {
                applicationStartTimeMs = clock.now()
                embrace.applicationInitStart()
                clock.tick(13)
            },
            testCaseAction = {
                clock.tick(44)
                embrace.applicationInitEnd()
                clock.tick(33)
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(6, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals(applicationStartTimeMs, coldAppStartupRootSpan().startEpochNanos.nanosToMillis())
                    assertEquals(applicationStartTimeMs, processInitSpan().startEpochNanos.nanosToMillis())
                }
            }
        )
    }

    @Test
    fun `start time in L matches SDK startup time if applicationInitEnd is not called`() {
        var sdkStartTime: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            preSdkStartAction = {
                embrace.applicationInitStart()
                clock.tick(13)
            },
            testCaseAction = {
                sdkStartTime = clock.now()
                clock.tick(44)
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(5, EmbType.Performance.Default).associateBy { it.name }) {
                    val observed = coldAppStartupRootSpan().startEpochNanos.nanosToMillis()
                    assertEquals(sdkStartTime, observed)
                }
            }
        )
    }

    @Test
    fun `applicationInitEnd call adds extra information`() {
        var applicationEndTimeMs: Long? = null
        var activityInitStartMs: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                clock.tick(44)
                applicationEndTimeMs = clock.now()
                embrace.applicationInitEnd()
                clock.tick(33)
                activityInitStartMs = clock.now()
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
            },
            otelExportAssertion = {
                with(awaitSpansWithType(6, EmbType.Performance.Default).associateBy { it.name }) {
                    assertEquals(applicationEndTimeMs, processInitSpan().endEpochNanos.nanosToMillis())
                    with(initGapSpan()) {
                        assertEquals(applicationEndTimeMs, startEpochNanos.nanosToMillis())
                        assertEquals(activityInitStartMs, endEpochNanos.nanosToMillis())
                    }
                }
            }
        )
    }

    @Test
    fun `cold startup waiting for app ready ended by a crash`() {
        var crashTimestamp: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true,
                    endStartupWithAppReady = true
                )
            ),
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false,
                )
                crashTimestamp = clock.now()
                simulateJvmUncaughtException(RuntimeException())
            },
            assertAction = {
                val session = payloadStorageService.getPersistedCrashedSession()
                val spans = session.findSpansOfType(EmbType.Performance.Default).associateBy { it.name }
                with(checkNotNull(spans["emb-app-startup-cold"])) {
                    assertError(ErrorCode.Failure)
                    assertEquals(crashTimestamp, checkNotNull(endTimeNanos).nanosToMillis())
                }

            }
        )
    }

    @Test
    fun `app backgrounded during cold startup while waiting for app ready`() {
        var backgroundTime: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true,
                    endStartupWithAppReady = true
                )
            ),
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = true,
                )
                backgroundTime = clock.now()
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val spans = session.findSpansOfType(EmbType.Performance.Default).associateBy { it.name }
                with(checkNotNull(spans["emb-app-startup-cold"])) {
                    assertError(ErrorCode.UserAbandon)
                    assertEquals(backgroundTime, checkNotNull(endTimeNanos).nanosToMillis())
                }

            }
        )
    }

    @Test
    fun `warm startup waiting for app ready ended by a crash`() {
        var startupActivityInitMs: Long? = null
        var crashTimestamp: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true,
                    endStartupWithAppReady = true
                )
            ),
            testCaseAction = {
                clock.tick(MAX_COLD_STARTUP_INIT_GAP_MS + 1)
                startupActivityInitMs = clock.now()
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = false
                )
                crashTimestamp = clock.now()
                simulateJvmUncaughtException(RuntimeException())
            },
            assertAction = {
                val session = payloadStorageService.getPersistedCrashedSession()
                val spans = session.findSpansOfType(EmbType.Performance.Default).associateBy { it.name }
                with(checkNotNull(spans["emb-app-startup-warm"])) {
                    assertError(ErrorCode.Failure)
                    assertEquals(startupActivityInitMs, checkNotNull(startTimeNanos).nanosToMillis())
                    assertEquals(crashTimestamp, checkNotNull(endTimeNanos).nanosToMillis())
                }
            }
        )
    }

    @Test
    fun `app backgrounded during warm startup while waiting for app ready`() {
        var startupActivityInitMs: Long? = null
        var backgroundTime: Long? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true,
                    endStartupWithAppReady = true
                )
            ),
            testCaseAction = {
                clock.tick(MAX_COLD_STARTUP_INIT_GAP_MS + 1)
                startupActivityInitMs = clock.now()
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    endInBackground = true,
                )
                backgroundTime = clock.now()
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val spans = session.findSpansOfType(EmbType.Performance.Default).associateBy { it.name }
                with(checkNotNull(spans["emb-app-startup-warm"])) {
                    assertError(ErrorCode.UserAbandon)
                    assertEquals(startupActivityInitMs, checkNotNull(startTimeNanos).nanosToMillis())
                    assertEquals(backgroundTime, checkNotNull(endTimeNanos).nanosToMillis())
                }

            }
        )
    }

    private fun Map<String, OtelJavaSpanData?>.coldAppStartupRootSpan() = getSpan("emb-app-startup-cold")
    private fun Map<String, OtelJavaSpanData?>.warmAppStartupRootSpan() = getSpan("emb-app-startup-warm")
    private fun Map<String, OtelJavaSpanData?>.processInitSpan() = getSpan("emb-process-init")
    private fun Map<String, OtelJavaSpanData?>.embraceInitSpan() = getSpan("emb-embrace-init")
    private fun Map<String, OtelJavaSpanData?>.initGapSpan() = getSpan("emb-activity-init-delay")
    private fun Map<String, OtelJavaSpanData?>.activityInitSpan() = getSpan("emb-activity-init")
    private fun Map<String, OtelJavaSpanData?>.activityResumeSpan() = getSpan("emb-activity-load")
    private fun Map<String, OtelJavaSpanData?>.appReadySpan() = getSpan("emb-app-ready")
    private fun Map<String, OtelJavaSpanData?>.getSpan(name: String) = this[name] ?: error("Span missing")

    private fun FakePayloadStorageService.getPersistedCrashedSession(): Envelope<SessionPartPayload> {
        return persistedSessionParts()
            .single { envelope ->
                envelope.getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID) != null
            }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
