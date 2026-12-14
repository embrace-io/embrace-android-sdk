package io.embrace.android.embracesdk.internal.prefs

import android.content.SharedPreferences
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSharedPreferences
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.prefs.LegacyPrefsFixtures.ALL_LIVE_KEYS
import io.embrace.android.embracesdk.internal.storage.SdkStorageLayout
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Red team, C1 file-backed storage and its migration, case F1-13: the process dies after `ordinals.bin` is committed
 * and before the asynchronous `apply()` that removes the SDK's keys reaches disk. SharedPrefsMigrator's contract is
 * that it "deletes the SDK's keys from the prefs" and that "Loaded prefs keys are removed whatever the outcome", so a
 * later launch should finish the removal. These keys hold the device ID, the user ID, and the user email, name and
 * personas that 10.0 removed.
 *
 * Belongs at
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/prefs/RedTeamSharedPrefsMigratorTest.kt
 *
 * Run: ./gradlew :embrace-android-core:testReleaseUnitTest --tests "*RedTeamSharedPrefsMigratorTest*"
 */
internal class RedTeamSharedPrefsMigratorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fileSystem = FileSystem.SYSTEM
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    private lateinit var installStateDir: Path
    private lateinit var prefsFile: Path

    @Before
    fun setUp() {
        val root = tmp.root.toOkioPath()
        installStateDir = root / "install_state"
        prefsFile = root / "shared_prefs" / "pkg_preferences.xml"
        fileSystem.createDirectories(installStateDir)
        fileSystem.createDirectories(checkNotNull(prefsFile.parent))
        fileSystem.write(prefsFile) { writeUtf8("<map />") }
    }

    @Test
    fun `a launch that dies before the key removal reaches disk leaves the next launch to remove the keys`() {
        val onDisk = FakeSharedPreferences().apply {
            seed(*ALL_LIVE_KEYS)
            seed("host.app.key" to "kept")
        }

        // first launch: the migration commits ordinals.bin, then the process dies before apply() is written
        assertTrue(migrate(DiesBeforeApply(onDisk)))
        assertTrue(fileSystem.exists(installStateDir / SdkStorageLayout.ORDINALS_FILE_NAME))
        assertEquals(ALL_LIVE_KEYS.size + 1, onDisk.all.size)

        // next launch: the prefs still hold every SDK key
        migrate(onDisk)

        assertEquals(mapOf("host.app.key" to "kept"), onDisk.all)
    }

    private fun migrate(loaded: SharedPreferences): Boolean = SharedPrefsMigrator(
        fileSystem = fileSystem,
        installStateDir = installStateDir,
        prefsFile = prefsFile,
        loadPrefs = { loaded },
        serializer = TestPlatformSerializer(),
        errorHandler = errorHandler,
        appFramework = AppFramework.Native,
        gate = PrefsMigrationGate(),
        liveNetworkCaptureRules = { emptyMap() },
    ).migrate()

    /**
     * Prefs whose `apply()` never reaches disk, as when the process is killed before Android writes the file.
     */
    private class DiesBeforeApply(private val impl: FakeSharedPreferences) : SharedPreferences by impl {
        override fun edit(): SharedPreferences.Editor {
            val editor = impl.edit()
            return object : SharedPreferences.Editor by editor {
                override fun apply() {
                    // the process died here
                }
            }
        }
    }
}
