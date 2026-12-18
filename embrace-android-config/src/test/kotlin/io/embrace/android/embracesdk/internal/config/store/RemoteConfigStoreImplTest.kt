package io.embrace.android.embracesdk.internal.config.store

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeThrowingSerializer
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigHttpResponse
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

internal class RemoteConfigStoreImplTest {

    private lateinit var store: RemoteConfigStoreImpl
    private lateinit var dir: File
    private var deviceId: String = "device-id"
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("test").toFile()
        store = createStore(TestPlatformSerializer(), dir)
    }

    @Test
    fun `construction does not touch the filesystem`() {
        val emptyDir = Files.createTempDirectory("empty").toFile()
        createStore(TestPlatformSerializer(), emptyDir)

        assertFalse(File(emptyDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME).exists())
        assertFalse(File(emptyDir, PersistedConfig.ETAG_FILE_NAME).exists())
        assertFalse(File(emptyDir, PersistedConfig.CACHED_CONFIG_FILE_NAME).exists())
    }

    @Test
    fun `storage dir is created on first save`() {
        val nestedDir = File(dir, "nested/config")
        assertFalse(nestedDir.exists())
        store = createStore(TestPlatformSerializer(), nestedDir)
        assertFalse(nestedDir.exists())

        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertEquals("etag", loaded.etag)
    }

    @Test
    fun `config without an etag loads from the json path`() {
        store.saveResponse(ConfigHttpResponse(RemoteConfig(25), "etag"))
        assertTrue(etagFile().exists())

        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, null))
        assertFalse(etagFile().exists())
        assertNull(checkNotNull(store.loadResponse()).etag)

        // force the slow path: a missing binary cache is a clean miss that falls back to json.
        cachedConfigFile().delete()

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertNull(loaded.etag)
    }

    @Test
    fun `test config store`() {
        assertNull(store.loadResponse())

        // store a config
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // load the config
        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertEquals("etag", loaded.etag)

        val newConfig = RemoteConfig(100)
        store.saveResponse(ConfigHttpResponse(newConfig, "another"))

        val newLoaded = checkNotNull(store.loadResponse())
        assertEquals(newConfig, newLoaded.cfg)
        assertEquals("another", newLoaded.etag)

        store.saveResponse(ConfigHttpResponse(newConfig, "another"))
        assertEquals(newConfig, newLoaded.cfg)
        assertEquals("another", newLoaded.etag)
    }

    @Test
    fun `fast path returns device id and delivered at from binary cache`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertEquals("etag", loaded.etag)
        assertEquals("device-id", loaded.deviceId)
        assertEquals(0L, loaded.deliveredAt)
        assertTrue(cachedConfigFile().exists())
    }

    @Test
    fun `an invalid stored etag is dropped on load`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "café"))

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertNull(loaded.etag)
    }

    @Test
    fun `json fallback has no etag`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))
        cachedConfigFile().delete()

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertNull(loaded.etag)
    }

    @Test
    fun `json fallback has no delivered at`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // force the slow path: a missing binary cache is a clean miss that falls back to json.
        cachedConfigFile().delete()

        val loaded = checkNotNull(store.loadResponse())
        assertNull(loaded.deliveredAt)
    }

    @Test
    fun `corrupt binary cache falls back to json path`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // corrupt the binary fast-path blob
        cachedConfigFile().writeBytes(byteArrayOf(1, 2, 3, 4))

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertNull(loaded.etag)
        // device id is only sourced from the binary fast-path, so the fallback omits it
        assertNull(loaded.deviceId)
    }

    @Test
    fun `corrupt binary cache is deleted to avoid reloading it`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))
        assertTrue(cachedConfigFile().exists())

        // overwrite the blob with a valid-length but wrong version header, which the binary format
        // rejects with an IllegalArgumentException (a deserialization error, not an IO error).
        cachedConfigFile().writeBytes(ByteArray(8))

        // the json fallback still loads...
        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        // ...and the corrupt blob is purged so it is never read a second time.
        assertFalse(cachedConfigFile().exists())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `unreadable binary cache is preserved as the error may be recoverable`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))
        assertTrue(cachedConfigFile().exists())

        // a truncated blob fails the readLong() header with an EOFException. That is an IO error
        // which may be transient (e.g. too many open FDs), so the file must not be deleted.
        cachedConfigFile().writeBytes(byteArrayOf(1, 2, 3, 4))

        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertTrue(cachedConfigFile().exists())
    }

    @Test
    fun `corrupt json config is deleted to avoid reloading it`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // force the slow path: a missing binary cache is a clean miss that falls back to json.
        cachedConfigFile().delete()

        // corrupt the canonical json so deserialization fails with an IllegalArgumentException.
        configFile().writeText("!!! not json !!!")

        // nothing loads...
        assertNull(store.loadResponse())
        // ...and the corrupt file is purged so it is never read a second time.
        assertFalse(configFile().exists())
        assertStoreFailTracked()
    }

    @Test
    fun `empty json config is not tracked`() {
        store.saveResponse(ConfigHttpResponse(RemoteConfig(50), "etag"))
        cachedConfigFile().delete()
        configFile().writeText("")

        assertNull(store.loadResponse())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `unreadable json config is preserved as the error may be recoverable`() {
        val serializer = TestPlatformSerializer()
        store = createStore(serializer, dir)

        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // force the slow path so the json deserialization is actually exercised.
        cachedConfigFile().delete()

        // make the next deserialization throw a non-IllegalArgumentException, standing in for a
        // recoverable IO error (e.g. too many open FDs) rather than corrupt data.
        serializer.errorOnNextOperation()

        // the load fails...
        assertNull(store.loadResponse())
        // ...but the file is intact so a later attempt can succeed once the error clears.
        assertTrue(configFile().exists())
        assertStoreFailTracked()
    }

    @Test
    fun `a non-Exception failure while loading degrades to no config`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))
        cachedConfigFile().delete()

        store = createStore(FakeThrowingSerializer(StackOverflowError()))

        assertNull(store.loadResponse())
        assertTrue(configFile().exists())
        assertStoreFailTracked()
    }

    @Test
    fun `missing or truncated files are not tracked`() {
        assertNull(store.loadResponse())
        store.saveResponse(ConfigHttpResponse(RemoteConfig(50), "etag"))
        cachedConfigFile().writeBytes(byteArrayOf(1, 2, 3, 4))
        checkNotNull(store.loadResponse())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `an io failure during save is not tracked`() {
        store = createStore(storageDir = File(dir, "file").apply { writeText("") })
        store.saveResponse(ConfigHttpResponse(RemoteConfig(50), "etag"))
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `binary cache only written after json files succeed`() {
        // force the binary write to fail while the canonical json + etag files still succeed
        store = createStore(deviceIdProvider = { error("device id unavailable") })

        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))

        // the failed blob is deleted so the fast path is skipped...
        assertFalse(cachedConfigFile().exists())

        assertStoreFailTracked()

        // ...but the json fallback was written successfully and still loads
        val loaded = checkNotNull(store.loadResponse())
        assertEquals(config, loaded.cfg)
        assertNull(loaded.etag)
        assertNull(loaded.deviceId)
    }

    @Test
    fun `a separate read dir is read but never written or deleted from`() {
        val config = RemoteConfig(50)
        store.saveResponse(ConfigHttpResponse(config, "etag"))
        val storageDir = Files.createTempDirectory("storage").toFile()
        store = createStore(storageDir = storageDir, readDir = dir)
        assertEquals(config, checkNotNull(store.loadResponse()).cfg)

        cachedConfigFile().writeText("corrupt")
        configFile().writeText("!!! not json !!!")
        assertNull(store.loadResponse())
        assertTrue(cachedConfigFile().exists())
        assertTrue(configFile().exists())

        val fresh = RemoteConfig(75)
        store.saveResponse(ConfigHttpResponse(fresh, "fresh"))
        assertEquals("!!! not json !!!", configFile().readText())
        assertEquals(fresh, checkNotNull(createStore(storageDir = storageDir).loadResponse()).cfg)
    }

    private fun createStore(
        serializer: PlatformSerializer = TestPlatformSerializer(),
        storageDir: File = dir,
        readDir: File = storageDir,
        deviceIdProvider: () -> String = { deviceId },
    ) = RemoteConfigStoreImpl(
        serializer = serializer,
        storageDir = storageDir,
        readDir = readDir,
        deviceIdProvider = deviceIdProvider,
        errorHandler = errorHandler,
    )

    private fun assertStoreFailTracked() {
        assertEquals(SdkErrorType.RemoteConfigStoreFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    private fun cachedConfigFile() = File(dir, PersistedConfig.CACHED_CONFIG_FILE_NAME)

    private fun configFile() = File(dir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME)

    private fun etagFile() = File(dir, PersistedConfig.ETAG_FILE_NAME)
}
