package io.embrace.android.embracesdk.internal.config.store

import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.cache.CachedConfiguration
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigHttpResponse
import io.embrace.android.embracesdk.internal.config.source.isValidEtag
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.serialization.EmbraceBinary
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import kotlinx.serialization.builtins.nullable
import java.io.File
import java.io.IOException

internal class RemoteConfigStoreImpl(
    private val serializer: PlatformSerializer,
    private val storageDir: File,
    private val readDir: File = storageDir,
    private val deliveredAtProvider: () -> Long = { 0L },
    private val deviceIdProvider: () -> String,
    private val errorHandler: ErrorHandler,
) : RemoteConfigStore {

    private val configFile by lazy { File(storageDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME) }
    private val etagFile by lazy { File(storageDir, PersistedConfig.ETAG_FILE_NAME) }

    // binary fast-path cache. Not created up-front: its absence is a clean cache miss that falls
    // back to [configFile]/[etagFile].
    private val cachedConfigFile by lazy { File(storageDir, PersistedConfig.CACHED_CONFIG_FILE_NAME) }

    override fun loadResponse(): StoredConfigResponse? = loadFromCache() ?: loadFromJson()

    private fun fileForRead(name: String): File = File(readDir, name)

    private fun loadFromCache(): StoredConfigResponse? {
        val file = fileForRead(PersistedConfig.CACHED_CONFIG_FILE_NAME)
        return try {
            val cached = file.inputStream().buffered().use {
                EmbraceBinary.decodeFromStream(CachedConfiguration.serializer(), it)
            }
            StoredConfigResponse(
                cfg = cached.remoteConfig,
                etag = cached.etag?.takeIf(::isValidEtag),
                deviceId = cached.deviceId,
                deliveredAt = cached.deliveredAt,
            )
        } catch (_: IllegalArgumentException) {
            // delete the cache file if it appears to be corrupted
            deleteIfInStorageDir(file)
            null
        } catch (_: IOException) {
            // assume error may be recoverable (e.g. transient IO)
            null
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigStoreFail, exc)
            null
        }
    }

    private fun loadFromJson(): StoredConfigResponse? {
        val file = fileForRead(PersistedConfig.CONFIG_RESPONSE_FILE_NAME)
        return try {
            // an empty file (e.g. a write interrupted by process death) would fail with an EOF
            // deserialization error. Treat it as a clean miss rather than tracking it. Missing files
            // also report a zero length, so don't delete here: that would be a main-thread disk write
            // on every fresh install, and the next successful fetch overwrites the file anyway.
            if (file.length() == 0L) {
                return null
            }
            val cfg = file.inputStream().buffered().use {
                serializer.fromJson(it, RemoteConfig.serializer())
            }
            // omit etag so the next request is unconditional, so the binary cache is regenerated
            StoredConfigResponse(
                cfg = cfg,
                etag = null,
                deviceId = null,
            )
        } catch (exc: IllegalArgumentException) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigStoreFail, exc)
            // delete the cache file if it appears to be corrupted
            deleteIfInStorageDir(file)
            null
        } catch (_: IOException) {
            // assume error may be recoverable (e.g. transient IO)
            null
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigStoreFail, exc)
            null
        }
    }

    override fun saveResponse(response: ConfigHttpResponse) {
        try {
            storageDir.mkdirs()
            configFile.outputStream().buffered().use { stream ->
                serializer.toJson(response.cfg, RemoteConfig.serializer().nullable, stream)
            }
            response.etag?.let(etagFile::writeText) ?: deleteQuietly(etagFile)
        } catch (exc: Throwable) {
            trackUnlessIo(exc)
            // paranoia: purge the cache
            // to avoid the possibility of getting trapped with stale config
            // where the SDK is disabled & persistence fails. In that scenario we prefer
            // the default SDK behavior which will fetch the correct config eventually
            purgeCache()
            return
        }

        // only write the binary fast-path cache once the canonical files are safely persisted, so
        // it can never disagree with the fallback path.
        saveCache(response)
    }

    private fun saveCache(response: ConfigHttpResponse) {
        try {
            // nothing to cache without a config; remove any stale blob so the fast path is skipped.
            val cfg = response.cfg ?: run {
                deleteQuietly(cachedConfigFile)
                return
            }
            val cached = CachedConfiguration(
                deviceId = deviceIdProvider(),
                etag = response.etag,
                remoteConfig = cfg,
                deliveredAt = deliveredAtProvider(),
            )
            cachedConfigFile.outputStream().buffered().use { stream ->
                EmbraceBinary.encodeToStream(CachedConfiguration.serializer(), cached, stream)
            }
        } catch (exc: Throwable) {
            trackUnlessIo(exc)
            // a partially-written or failed blob must not be read back: delete it and rely on the
            // fallback path that was already written successfully.
            deleteQuietly(cachedConfigFile)
        }
    }

    private fun purgeCache() {
        deleteQuietly(configFile)
        deleteQuietly(etagFile)
        deleteQuietly(cachedConfigFile)
    }

    private fun trackUnlessIo(exc: Throwable) {
        if (exc !is IOException) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigStoreFail, exc)
        }
    }

    private fun deleteIfInStorageDir(file: File) {
        if (file.parentFile == storageDir) {
            deleteQuietly(file)
        }
    }

    private fun deleteQuietly(file: File) {
        runCatching { file.delete() }
    }
}
