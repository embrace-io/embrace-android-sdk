package io.embrace.android.embracesdk.internal.envelope.resource

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDevice
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.capture.metadata.AppEnvironment
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EnvelopeResourceSourceImplTest {

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Test
    fun getEnvelopeResource() {
        val hostedSdkVersionInfo =
            createHostedSdkVersionInfo(AppFramework.Unity, FakePersistedSdkStateStore(), errorHandler)
        hostedSdkVersionInfo.update {
            hostedSdkVersion = "1.2.0"
            hostedPlatformVersion = "19"
        }
        val source = EnvelopeResourceSourceImpl(
            FakeConfigService(),
            hostedSdkVersionInfo,
            FakePersistedSdkStateStore(),
            AppEnvironment.Environment.Prod,
            FakeDevice(),
            "",
            53,
            { "fakeReactNativeBundleId" },
            { InstallSource("com.android.vending", "com.android.chrome", 2) },
            { false },
            errorHandler,
        )
        val envelope = source.getEnvelopeResource()

        assertEquals("2.5.1", envelope.appVersion)
        assertEquals(AppFramework.Native, envelope.appFramework)
        assertEquals("com.fake.package", envelope.appEcosystemId)
        assertEquals("fakeBuildId", envelope.buildId)
        assertEquals("fakeBuildType", envelope.buildType)
        assertEquals("fakeBuildFlavor", envelope.buildFlavor)
        assertEquals("prod", envelope.environment)
        assertEquals("99", envelope.bundleVersion)
        assertEquals(53, envelope.sdkSimpleVersion)
        assertEquals("fakeReactNativeBundleId", envelope.reactNativeBundleId)
        assertEquals("1.2.0", envelope.hostedSdkVersion)
        assertEquals("19", envelope.hostedPlatformVersion)
        assertEquals("Samsung", envelope.deviceManufacturer)
        assertEquals("Galaxy S10", envelope.deviceModel)
        assertEquals("arm64-v8a", envelope.deviceArchitecture)
        assertEquals(false, envelope.jailbroken)
        assertEquals(10000000L, envelope.diskTotalCapacity)
        assertEquals("linux", envelope.osType)
        assertEquals("android", envelope.osName)
        assertEquals("8.0.0", envelope.osVersion)
        assertEquals("26", envelope.osCode)
        assertEquals("1920x1080", envelope.screenResolution)
        assertEquals(8, envelope.numCores)
        assertEquals(true, envelope.usesEmmcStorage)
        assertEquals("SM8450", envelope.deviceSocModel)
        assertEquals("com.android.vending", envelope.installerPackageName)
        assertEquals("com.android.chrome", envelope.initiatingPackageName)
        assertEquals(2, envelope.packageSource)
    }

    @Test
    fun `listener is invoked with the current resource upon registration`() {
        val source = createSource(FakeDevice())
        val observed = mutableListOf<EnvelopeResource>()

        source.addChangeListener(observed::add)

        assertEquals(1, observed.size)
        assertEquals(source.getEnvelopeResource(), observed.single())
    }

    @Test
    fun `a changed value notifies listeners`() {
        val device = FakeDevice(screenResolution = "")
        val source = createSource(device)
        val observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(observed::add)

        device.screenResolution = "1920x1080"
        source.notifyIfChanged()

        assertEquals(2, observed.size)
        assertEquals("", observed.first().screenResolution)
        assertEquals("1920x1080", observed.last().screenResolution)
    }

    @Test
    fun `the install source is added once read and listeners are notified`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val tracker = InstallSourceTracker(
            reader = { InstallSource("com.android.vending", null, 2) },
            backgroundWorker = BackgroundWorker(executor),
            errorHandler = errorHandler,
        )
        val source = createSource(FakeDevice(), installSourceProvider = { tracker.installSource })
        val observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(observed::add)
        tracker.startAsyncRetrieval(source::notifyIfChanged)

        assertNull(source.getEnvelopeResource().installerPackageName)
        assertNull(source.getEnvelopeResource().packageSource)

        executor.runCurrentlyBlocked()

        assertEquals(2, observed.size)
        assertEquals("com.android.vending", observed.last().installerPackageName)
        assertNull(observed.last().initiatingPackageName)
        assertEquals(2, observed.last().packageSource)
    }

    @Test
    fun `an unchanged resource does not notify listeners`() {
        val source = createSource(FakeDevice())
        val observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(observed::add)

        repeat(5) { source.notifyIfChanged() }

        assertEquals(1, observed.size)
    }

    @Test
    fun `adding an extra notifies listeners only when the value changes`() {
        val source = createSource(FakeDevice())
        val observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(observed::add)

        source.add("key", "value")
        assertEquals(2, observed.size)
        assertEquals("value", observed.last().extras["key"])

        // re-adding the same value leaves the resource untouched
        source.add("key", "value")
        assertEquals(2, observed.size)

        source.add("key", "other")
        assertEquals(3, observed.size)
        assertEquals("other", observed.last().extras["key"])
    }

    @Test
    fun `a hosted build id is persisted, added on the next launch, and replaced by that launch's non-empty value`() {
        val stateStore = FakePersistedSdkStateStore()
        createSource(FakeDevice(), stateStore = stateStore).apply {
            add(HostedBuildId.KEY_UNITY_BUILD_ID, "")
            add(HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER, "")
            val extras = getEnvelopeResource().extras
            assertFalse(extras.containsKey(HostedBuildId.KEY_UNITY_BUILD_ID))
            assertFalse(extras.containsKey(HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER))
            assertEquals(0, stateStore.updateCount)
            assertNull(stateStore.state.hostedBuildId)

            add(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid")
            add(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid")
            add("key", "value")
        }
        assertEquals(1, stateStore.updateCount)
        assertEquals(1, stateStore.writeSoonCount)
        assertEquals(0, stateStore.updatesSinceWriteSoon)
        assertEquals(HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "build-guid"), stateStore.state.hostedBuildId)

        val nextLaunch = createSource(FakeDevice(), stateStore = stateStore)
        val extras = nextLaunch.getEnvelopeResource().extras
        assertEquals("build-guid", extras[HostedBuildId.KEY_UNITY_BUILD_ID])
        assertFalse(extras.containsKey("key"))

        nextLaunch.add(HostedBuildId.KEY_UNITY_BUILD_ID, "new-guid")
        assertEquals("new-guid", nextLaunch.getEnvelopeResource().extras[HostedBuildId.KEY_UNITY_BUILD_ID])
        assertEquals(HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "new-guid"), stateStore.state.hostedBuildId)

        nextLaunch.add(HostedBuildId.KEY_UNITY_BUILD_ID, "")
        assertEquals("new-guid", nextLaunch.getEnvelopeResource().extras[HostedBuildId.KEY_UNITY_BUILD_ID])
        assertEquals(HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "new-guid"), stateStore.state.hostedBuildId)
        assertEquals(
            "new-guid",
            createSource(FakeDevice(), stateStore = stateStore).getEnvelopeResource().extras[HostedBuildId.KEY_UNITY_BUILD_ID],
        )

        nextLaunch.add(HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER, "")
        assertFalse(nextLaunch.getEnvelopeResource().extras.containsKey(HostedBuildId.KEY_JAVASCRIPT_PATCH_NUMBER))
        assertEquals(HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "new-guid"), stateStore.state.hostedBuildId)

        nextLaunch.add("key", "")
        assertEquals("", nextLaunch.getEnvelopeResource().extras["key"])
    }

    @Test
    fun `an extra that collides with a built-in field is reported`() {
        val source = createSource(FakeDevice())
        source.add("hosted_platform_version", "0.72")

        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.EnvelopeResourceKeyConflict.toString(), error.msg)
        assertEquals(
            "Envelope resource extra 'hosted_platform_version' collides with a built-in resource field " +
                "(appFramework=Native)",
            error.throwable?.message,
        )
        assertEquals("0.72", source.getEnvelopeResource().extras["hosted_platform_version"])
    }

    @Test
    fun `an extra with a custom key is not reported`() {
        createSource(FakeDevice()).add("key", "value")
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `every listener is notified even if one throws`() {
        val device = FakeDevice(screenResolution = "")
        val source = createSource(device)
        val observed = mutableListOf<EnvelopeResource>()

        source.addChangeListener { error("listener failed") }
        source.addChangeListener(observed::add)

        device.screenResolution = "1920x1080"
        source.notifyIfChanged()

        assertEquals(2, observed.size)
        assertEquals("1920x1080", observed.last().screenResolution)
        assertEquals(
            List(2) { SdkErrorType.SessionPartListenerFail.toString() },
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    @Test
    fun `no resource is built when nothing is listening`() {
        var built = false
        val device = object : Device by FakeDevice() {
            override val screenResolution: String
                get() {
                    built = true
                    return "1920x1080"
                }
        }
        val source = createSource(device)

        source.notifyIfChanged()
        assertTrue(!built)

        val observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(observed::add)
        assertTrue(built)
        assertSame(observed.single(), observed.last())
    }

    @Test
    fun `no pct rollouts key when none are enabled`() {
        val resource = createSource(FakeDevice()).getEnvelopeResource()
        assertFalse(resource.extras.containsKey(EnvelopeResourceSourceImpl.KEY_PCT_ROLLOUTS))
    }

    @Test
    fun `enabled pct rollouts are added to the resource alongside other extras`() {
        val configService = FakeConfigService(
            enabledPctRollouts = listOf("mfp", "aei"),
        )
        val source = createSource(FakeDevice(), configService)
        source.add("key", "value")

        assertEquals(
            mapOf(
                "key" to "value",
                EnvelopeResourceSourceImpl.KEY_PCT_ROLLOUTS to
                    "aei;mfp",
                EnvelopeResourceSourceImpl.KEY_OTEL_SDK_MODE to EnvelopeResourceSourceImpl.OTEL_SDK_MODE_COMPAT,
            ),
            source.getEnvelopeResource().extras,
        )
    }

    @Test
    fun `otel sdk mode is always present`() {
        assertEquals(
            EnvelopeResourceSourceImpl.OTEL_SDK_MODE_COMPAT,
            createSource(FakeDevice()).getEnvelopeResource().extras[EnvelopeResourceSourceImpl.KEY_OTEL_SDK_MODE],
        )
        assertEquals(
            EnvelopeResourceSourceImpl.OTEL_SDK_MODE_REGULAR,
            createSource(FakeDevice(), useKotlinSdk = true)
                .getEnvelopeResource().extras[EnvelopeResourceSourceImpl.KEY_OTEL_SDK_MODE],
        )
    }

    private fun createSource(
        device: Device,
        configService: FakeConfigService = FakeConfigService(),
        useKotlinSdk: Boolean = false,
        installSourceProvider: () -> InstallSource? = { null },
        stateStore: FakePersistedSdkStateStore = FakePersistedSdkStateStore(),
    ) = EnvelopeResourceSourceImpl(
        configService,
        createHostedSdkVersionInfo(AppFramework.Unity, stateStore, errorHandler),
        stateStore,
        AppEnvironment.Environment.Prod,
        device,
        "",
        53,
        { "fakeReactNativeBundleId" },
        installSourceProvider,
        { useKotlinSdk },
        errorHandler,
    )
}
