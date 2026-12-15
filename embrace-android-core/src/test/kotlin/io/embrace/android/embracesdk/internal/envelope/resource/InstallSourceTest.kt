package io.embrace.android.embracesdk.internal.envelope.resource

import android.content.pm.InstallSourceInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [PackageManager] and [InstallSourceInfo] are mocked: the former has hundreds of abstract methods and the latter
 * has no public constructor, so neither can be reasonbly faked.
 */
internal class InstallSourceTest {

    private lateinit var packageManager: PackageManager
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val executor = BlockingScheduledExecutorService(blockingMode = true)

    @Before
    fun setUp() {
        packageManager = mockk()
    }

    @Test
    fun `each install path on API 33+ reports the raw install source info`() {
        val cases = mapOf(
            "play" to installSourceInfo(PLAY, PLAY, PackageInstaller.PACKAGE_SOURCE_STORE),
            "galaxy store" to installSourceInfo(GALAXY_STORE, GALAXY_STORE, PackageInstaller.PACKAGE_SOURCE_STORE),
            "package installer" to installSourceInfo(
                PACKAGE_INSTALLER,
                CHROME,
                PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE,
            ),
            "no installer" to installSourceInfo(null, null, PackageInstaller.PACKAGE_SOURCE_UNSPECIFIED),
            "adb" to installSourceInfo(null, SHELL, PackageInstaller.PACKAGE_SOURCE_UNSPECIFIED),
            "firebase app distribution" to installSourceInfo(
                APP_DISTRIBUTION,
                APP_DISTRIBUTION,
                PackageInstaller.PACKAGE_SOURCE_OTHER,
            ),
        )
        val expected = mapOf(
            "play" to InstallSource(PLAY, null, PackageInstaller.PACKAGE_SOURCE_STORE),
            "galaxy store" to InstallSource(GALAXY_STORE, null, PackageInstaller.PACKAGE_SOURCE_STORE),
            "package installer" to InstallSource(
                PACKAGE_INSTALLER,
                CHROME,
                PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE,
            ),
            "no installer" to InstallSource(null, null, null),
            "adb" to InstallSource(null, SHELL, null),
            "firebase app distribution" to InstallSource(
                APP_DISTRIBUTION,
                null,
                PackageInstaller.PACKAGE_SOURCE_OTHER,
            ),
        )

        val observed = cases.mapValues { (_, info) ->
            every { packageManager.getInstallSourceInfo(PACKAGE_NAME) } returns info
            read(Build.VERSION_CODES.TIRAMISU)
        }
        assertEquals(expected, observed)
    }

    @Test
    fun `package source is not read below API 33`() {
        // the mock throws if packageSource is read
        every { packageManager.getInstallSourceInfo(PACKAGE_NAME) } returns installSourceInfo(PLAY, CHROME, null)
        listOf(Build.VERSION_CODES.R, Build.VERSION_CODES.S_V2).forEach {
            assertEquals(InstallSource(PLAY, CHROME, null), read(it))
        }
    }

    @Test
    fun `empty package names are kept as read`() {
        every { packageManager.getInstallSourceInfo(PACKAGE_NAME) } returns installSourceInfo("", CHROME, null)
        assertEquals(InstallSource("", CHROME, null), read(Build.VERSION_CODES.R))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `below API 30 the installer comes from the deprecated call`() {
        every { packageManager.getInstallerPackageName(PACKAGE_NAME) } returns PLAY
        assertEquals(InstallSource(PLAY, null, null), read(Build.VERSION_CODES.Q))

        every { packageManager.getInstallerPackageName(PACKAGE_NAME) } returns null
        assertEquals(InstallSource(null, null, null), read(Build.VERSION_CODES.Q))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `a failing install source info call falls back to the deprecated call`() {
        every { packageManager.getInstallSourceInfo(PACKAGE_NAME) } throws PackageManager.NameNotFoundException()
        every { packageManager.getInstallerPackageName(PACKAGE_NAME) } returns PLAY
        assertEquals(InstallSource(PLAY, null, null), read(Build.VERSION_CODES.TIRAMISU))

        every { packageManager.getInstallerPackageName(PACKAGE_NAME) } throws IllegalArgumentException()
        assertEquals(InstallSource(null, null, null), read(Build.VERSION_CODES.TIRAMISU))
    }

    @Test
    fun `the install source is absent until the worker reads it`() {
        val tracker = tracker { SOURCE }
        var retrieved = 0

        tracker.startAsyncRetrieval { retrieved++ }
        assertNull(tracker.installSource)
        assertEquals(0, retrieved)

        executor.runCurrentlyBlocked()
        assertEquals(SOURCE, tracker.installSource)
        assertEquals(1, retrieved)
    }

    @Test
    fun `a second retrieval reads again and keeps the last source`() {
        var reads = 0
        val tracker = tracker { SOURCE.copy(packageSource = ++reads) }
        var retrieved = 0

        tracker.startAsyncRetrieval { retrieved++ }
        tracker.startAsyncRetrieval { retrieved++ }
        executor.runCurrentlyBlocked()

        assertEquals(SOURCE.copy(packageSource = 2), tracker.installSource)
        assertEquals(2, retrieved)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a throwing callback keeps the install source and is reported`() {
        val tracker = tracker { SOURCE }

        tracker.startAsyncRetrieval { error("callback failed") }
        executor.runCurrentlyBlocked()

        assertEquals(SOURCE, tracker.installSource)
        assertEquals(
            SdkErrorType.InstallSourceCaptureFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
    }

    @Test
    fun `a failing read leaves the install source absent and is reported`() {
        val tracker = tracker { error("read failed") }
        var retrieved = false

        tracker.startAsyncRetrieval { retrieved = true }
        executor.runCurrentlyBlocked()

        assertNull(tracker.installSource)
        assertFalse(retrieved)
        assertEquals(
            SdkErrorType.InstallSourceCaptureFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
    }

    private fun tracker(reader: () -> InstallSource) = InstallSourceTracker(
        reader = reader,
        backgroundWorker = BackgroundWorker(executor),
        errorHandler = errorHandler,
    )

    private fun read(sdkInt: Int): InstallSource =
        readInstallSource(packageManager, PACKAGE_NAME, VersionChecker { it <= sdkInt })

    private fun installSourceInfo(installer: String?, initiator: String?, packageSource: Int?): InstallSourceInfo =
        mockk {
            every { installingPackageName } returns installer
            every { initiatingPackageName } returns initiator
            if (packageSource != null) {
                every { this@mockk.packageSource } returns packageSource
            }
        }

    private companion object {
        const val PACKAGE_NAME = "io.embrace.test"
        const val PLAY = "com.android.vending"
        const val GALAXY_STORE = "com.sec.android.app.samsungapps"
        const val PACKAGE_INSTALLER = "com.google.android.packageinstaller"
        const val CHROME = "com.android.chrome"
        const val SHELL = "com.android.shell"
        const val APP_DISTRIBUTION = "dev.firebase.appdistribution"
        val SOURCE = InstallSource(PLAY, null, PackageInstaller.PACKAGE_SOURCE_STORE)
    }
}
