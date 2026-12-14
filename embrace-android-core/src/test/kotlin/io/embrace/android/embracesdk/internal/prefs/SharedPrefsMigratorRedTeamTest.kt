package io.embrace.android.embracesdk.internal.prefs

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSharedPreferences
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.storage.SdkStorageLayout
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.store.file.FilePersistedSdkStateStore
import io.embrace.android.embracesdk.internal.store.file.MmapOrdinalStore
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/prefs/SharedPrefsMigratorRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.prefs.SharedPrefsMigratorRedTeamTest"
 */
internal class SharedPrefsMigratorRedTeamTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fileSystem = FileSystem.SYSTEM
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val executor = BlockingScheduledExecutorService(blockingMode = true)
    private val worker = BackgroundWorker(executor)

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

    /**
     * Finding 3 (C1 / F1-12, F1-17): When a previous launch died after writing persisted_sdk_state.bin and before
     * committing ordinals.bin, and the retry launch has prefs with no identity (or a failing load()), onDecoded()
     * wakes the stores BEFORE writeInstallState deletes STATE_FILE_NAMES. FilePersistedSdkStateStore (seeded with
     * initial = null) reads the stale persisted_sdk_state.bin from disk without scheduling a write, and then
     * writeInstallState deletes the file, leaving Launch 2 and Launch 3 with different device IDs.
     */
    @Test
    fun `stores woken by onDecoded when migrated is null do not read stale state files that writeInstallState then deletes`() {
        val statePath = installStateDir / SdkStorageLayout.PERSISTED_SDK_STATE_FILE_NAME
        FilePersistedSdkStateStore.create(
            fileSystem,
            statePath,
            PersistedSdkState(deviceId = "dead-launch-device-id", installTimestampMs = 100L, userId = "stale-user"),
        )

        val decoded = CountDownLatch(1)
        val storeReadDone = CountDownLatch(1)
        val pausedFs = object : ForwardingFileSystem(fileSystem) {
            override fun delete(path: Path, mustExist: Boolean) {
                if (path == statePath) {
                    storeReadDone.await(5, TimeUnit.SECONDS)
                }
                super.delete(path, mustExist)
            }
        }

        val gate = PrefsMigrationGate()
        val migrator = SharedPrefsMigrator(
            fileSystem = pausedFs,
            installStateDir = installStateDir,
            prefsFile = prefsFile,
            loadPrefs = { FakeSharedPreferences() }, // prefs file exists, no identity -> migrated == null
            serializer = TestPlatformSerializer(),
            errorHandler = errorHandler,
            appFramework = AppFramework.Native,
            gate = gate,
            liveNetworkCaptureRules = { emptyMap() },
            onDecoded = { decoded.countDown() },
        )

        val migrationThread = thread { migrator.migrate() }
        assertTrue(decoded.await(5, TimeUnit.SECONDS))

        gate.settle()
        val launch2Store = FilePersistedSdkStateStore(
            fileSystem = fileSystem,
            path = statePath,
            worker = worker,
            errorHandler = errorHandler,
            clock = FakeClock(500L),
            uuidSource = TestUuidSource(),
            initial = gate.migrated?.persistedSdkState,
            writes = gate.writes,
        )
        val launch2DeviceId = launch2Store.snapshot().deviceId
        storeReadDone.countDown()

        migrationThread.join(5_000)
        executor.runCurrentlyBlocked()

        // Next launch (migrated == true) reads persisted_sdk_state.bin from disk.
        val launch3Store = FilePersistedSdkStateStore(
            fileSystem = fileSystem,
            path = statePath,
            worker = worker,
            errorHandler = errorHandler,
            clock = FakeClock(600L),
            uuidSource = TestUuidSource(),
        )
        assertNotEquals("Launch 2 should not have adopted the dead launch's state", "dead-launch-device-id", launch2DeviceId)
        assertEquals("Launch 2 and Launch 3 must share the same persisted device ID", launch2DeviceId, launch3Store.snapshot().deviceId)
    }

    /**
     * Finding 9 (C1 / F1-21): Two concurrent migrators (two processes starting on the first upgrade launch)
     * share the hardcoded filename ordinals.bin.staged.tmp. Process B unlinks Process A's mapped staged file,
     * causing Process A's live MmapOrdinalStore increments to go to an unlinked inode and never reach ordinals.bin.
     */
    @Test
    fun `two concurrent migrators do not unlink each other's staged ordinals file`() {
        val prefsA = FakeSharedPreferences().apply {
            edit().putString("io.embrace.deviceid", "dev-1").putLong("io.embrace.installtimestamp", 1L).putInt(Ordinal.Session.key, 10).commit()
        }
        val prefsB = FakeSharedPreferences().apply {
            edit().putString("io.embrace.deviceid", "dev-1").putLong("io.embrace.installtimestamp", 1L).putInt(Ordinal.Session.key, 10).commit()
        }

        val aStaged = CountDownLatch(1)
        val bStaged = CountDownLatch(1)
        val gateA = PrefsMigrationGate()
        val gateB = PrefsMigrationGate()

        val migratorA = SharedPrefsMigrator(
            fileSystem = fileSystem,
            installStateDir = installStateDir,
            prefsFile = prefsFile,
            loadPrefs = { prefsA },
            serializer = TestPlatformSerializer(),
            errorHandler = errorHandler,
            appFramework = AppFramework.Native,
            gate = gateA,
            liveNetworkCaptureRules = { emptyMap() },
            onDecoded = {
                aStaged.countDown()
                bStaged.await(5, TimeUnit.SECONDS)
            },
        )
        val migratorB = SharedPrefsMigrator(
            fileSystem = fileSystem,
            installStateDir = installStateDir,
            prefsFile = prefsFile,
            loadPrefs = { prefsB },
            serializer = TestPlatformSerializer(),
            errorHandler = errorHandler,
            appFramework = AppFramework.Native,
            gate = gateB,
            liveNetworkCaptureRules = { emptyMap() },
            onDecoded = { bStaged.countDown() },
        )

        val threadA = thread { migratorA.migrate() }
        assertTrue(aStaged.await(5, TimeUnit.SECONDS))
        // Process A adopts its staged ordinals and increments Session to 11.
        gateA.settle()
        val processAOrdinals = checkNotNull(gateA.ordinals)
        assertEquals(11, processAOrdinals.incrementAndGet(Ordinal.Session))

        // Process B stages into the same hardcoded ordinals.bin.staged.tmp, unlinking Process A's inode.
        val threadB = thread { migratorB.migrate() }
        threadA.join(5_000)
        threadB.join(5_000)

        val reopened = checkNotNull(MmapOrdinalStore.open((installStateDir / SdkStorageLayout.ORDINALS_FILE_NAME).toFile(), errorHandler))
        assertEquals("Process A's increment (11) should be preserved in ordinals.bin", 12, reopened.incrementAndGet(Ordinal.Session))
    }

    /**
     * C1 / F1-3: Legacy prefs holding ordinal values below -1, at Int.MAX_VALUE, and a network capture key
     * equal to the prefix with an empty rule ID.
     */
    @Test
    fun `legacy prefs reader handles negative ordinals, Int MAX_VALUE, and empty network capture rule id`() {
        val all = mapOf<String, Any>(
            "io.embrace.deviceid" to "dev",
            "io.embrace.installtimestamp" to 1L,
            Ordinal.Crash.key to -2,
            Ordinal.Session.key to Int.MAX_VALUE,
            "io.embrace.networkcapturerule" to 3,
        )
        val snapshot = LegacyPrefsReader(all, TestPlatformSerializer(), errorHandler, AppFramework.Native).read()
        assertNotNull(snapshot)
        assertEquals(-2, snapshot?.ordinals?.get(Ordinal.Crash))
        assertEquals(Int.MAX_VALUE, snapshot?.ordinals?.get(Ordinal.Session))
        assertEquals(mapOf("" to 3), snapshot?.networkCaptureRemaining)
    }
}
