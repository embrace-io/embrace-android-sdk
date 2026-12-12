package io.embrace.android.embracesdk.internal.prefs

import android.content.SharedPreferences
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSharedPreferences
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.prefs.LegacyPrefsFixtures.ALL_LIVE_KEYS
import io.embrace.android.embracesdk.internal.storage.SdkStorageLayout
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Belongs at: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/prefs/RedTeamPrefsMigrationTest.kt
 * Red-team test for F25.
 */
internal class RedTeamPrefsMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `F25 a dead launch's state file is deleted before the stores are released`() {
        val fileSystem = FileSystem.SYSTEM
        val root = tmp.root.toOkioPath()
        val installStateDir = root / "install_state"
        val prefsFile = root / "shared_prefs" / "pkg_preferences.xml"
        fileSystem.createDirectories(installStateDir)
        fileSystem.createDirectories(checkNotNull(prefsFile.parent))
        fileSystem.write(prefsFile) { writeUtf8("<map />") }
        val stale = installStateDir / SdkStorageLayout.PERSISTED_SDK_STATE_FILE_NAME
        fileSystem.write(stale) { writeUtf8("dead launch") }
        val prefs = FakeSharedPreferences().apply { seed(*ALL_LIVE_KEYS) }
        val unloadable = object : SharedPreferences by prefs {
            override fun getAll(): Map<String, *> = error("load failed")
        }
        var staleWhenReleased: Boolean? = null

        SharedPrefsMigrator(
            fileSystem = fileSystem,
            installStateDir = installStateDir,
            prefsFile = prefsFile,
            loadPrefs = { unloadable },
            serializer = TestPlatformSerializer(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            appFramework = AppFramework.Native,
            gate = PrefsMigrationGate(),
            liveNetworkCaptureRules = { emptyMap() },
            onDecoded = { staleWhenReleased = fileSystem.exists(stale) },
        ).migrate()

        assertTrue("stale state file still existed when the stores were released", staleWhenReleased == false)
    }
}
