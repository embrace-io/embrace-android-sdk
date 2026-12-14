package io.embrace.android.embracesdk.internal.envelope.resource

import android.content.pm.InstallSourceInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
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
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/envelope/resource/HostedBuildIdAndInstallSourceRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.envelope.resource.HostedBuildIdAndInstallSourceRedTeamTest"
 */
internal class HostedBuildIdAndInstallSourceRedTeamTest {

    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    /**
     * Finding 5 (C1 / A4-2): At 9.5.0, setUnityBuildGuid("") and setJavaScriptPatchNumber("") ignored empty values.
     * At c9e594e9d, EnvelopeResourceSourceImpl.add("unity_build_id", "") overwrites a valid persisted build ID with "".
     */
    @Test
    fun `empty hosted build id does not overwrite a persisted build id`() {
        val stateStore = FakePersistedSdkStateStore().apply {
            update { hostedBuildId = HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "valid-build-guid") }
        }
        val source = createSource(stateStore = stateStore)

        source.add(HostedBuildId.KEY_UNITY_BUILD_ID, "")

        assertEquals(
            HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "valid-build-guid"),
            stateStore.snapshot().hostedBuildId,
        )
    }

    /**
     * Finding 11 (C3 / case 13): Adding a second change listener after installSource changed (before notifyIfChanged
     * runs) updates lastEmitted and notifies only the new listener, causing notifyIfChanged() to skip the first listener.
     */
    @Test
    fun `adding a second listener before notifyIfChanged does not suppress notification to existing listeners`() {
        var installSource: InstallSource? = null
        val source = createSource(installSourceProvider = { installSource })

        val listener1Observed = mutableListOf<EnvelopeResource>()
        val listener2Observed = mutableListOf<EnvelopeResource>()
        source.addChangeListener(listener1Observed::add)

        // InstallSourceTracker sets installSource, and before notifyIfChanged() acquires lock, a second listener registers.
        installSource = InstallSource("com.android.vending", null, PackageInstaller.PACKAGE_SOURCE_STORE)
        source.addChangeListener(listener2Observed::add)
        source.notifyIfChanged()

        assertEquals(
            "Existing listener must still observe the new install source",
            "com.android.vending",
            listener1Observed.last().installerPackageName,
        )
    }

    /**
     * C3 / case 8: A throwing onRetrieved callback is reported as InstallSourceCaptureFail while keeping installSource.
     */
    @Test
    fun `throwing onRetrieved callback tracks InstallSourceCaptureFail and preserves installSource`() {
        val executor = BlockingScheduledExecutorService(blockingMode = false)
        val expected = InstallSource("com.android.vending", null, PackageInstaller.PACKAGE_SOURCE_STORE)
        val tracker = InstallSourceTracker(
            reader = { expected },
            backgroundWorker = BackgroundWorker(executor),
            errorHandler = errorHandler,
        )

        tracker.startAsyncRetrieval { error("listener blew up") }

        assertEquals(expected, tracker.installSource)
        assertEquals(
            listOf(SdkErrorType.InstallSourceCaptureFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    /**
     * C3 / cases 4, 6, 16: Exact API 30 boundary reads initiatingPackageName without packageSource;
     * throwing both APIs returns all-null with no error tracked; empty installer string passes through verbatim.
     */
    @Test
    fun `readInstallSource handles API 30 boundary, dual failure without error, and empty package name`() {
        val pm = mockk<PackageManager>()
        val info = mockk<InstallSourceInfo>()
        every { info.installingPackageName } returns ""
        every { info.initiatingPackageName } returns "com.example.init"
        every { pm.getInstallSourceInfo("pkg") } returns info

        val api30 = readInstallSource(pm, "pkg", VersionChecker { min -> Build.VERSION_CODES.R >= min })
        assertEquals(InstallSource("", "com.example.init", null), api30)

        every { pm.getInstallSourceInfo("pkg") } throws PackageManager.NameNotFoundException("missing")
        @Suppress("DEPRECATION")
        every { pm.getInstallerPackageName("pkg") } throws IllegalArgumentException("missing")
        val failed = readInstallSource(pm, "pkg", VersionChecker { min -> Build.VERSION_CODES.TIRAMISU >= min })
        assertEquals(InstallSource(null, null, null), failed)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    private fun createSource(
        stateStore: FakePersistedSdkStateStore = FakePersistedSdkStateStore(),
        installSourceProvider: () -> InstallSource? = { null },
    ): EnvelopeResourceSourceImpl = EnvelopeResourceSourceImpl(
        configService = FakeConfigService(),
        hosted = createHostedSdkVersionInfo(AppFramework.Unity, stateStore, errorHandler),
        stateStore = stateStore,
        environment = AppEnvironment.Environment.Prod,
        device = FakeDevice(),
        versionName = "10.0.0",
        versionCode = 100,
        rnBundleIdProvider = { null },
        installSourceProvider = installSourceProvider,
        useKotlinSdkProvider = { false },
        errorHandler = errorHandler,
    )
}
