package io.embrace.android.embracesdk.internal.config.source

import io.embrace.android.embracesdk.internal.config.instrumented.schema.InstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.utils.BoundedInputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.GzipSource
import okio.buffer
import java.io.IOException

class OkHttpRemoteConfigSource internal constructor(
    private val okhttpClient: Lazy<OkHttpClient>,
    private val serializer: PlatformSerializer,
    configEndpoint: Lazy<ConfigEndpoint>,
    private val errorHandler: ErrorHandler,
) : RemoteConfigSource {

    /**
     * The endpoint is resolved on the first request, so constructing the source neither reads the
     * device ID nor requires an app ID.
     */
    constructor(
        okhttpClient: Lazy<OkHttpClient>,
        serializer: PlatformSerializer,
        instrumentedConfig: InstrumentedConfig,
        deviceIdProvider: () -> String,
        sdkVersion: String,
        apiLevel: Int,
        errorHandler: ErrorHandler,
    ) : this(
        okhttpClient,
        serializer,
        lazy {
            ConfigEndpoint(
                deviceIdProvider(),
                instrumentedConfig.project.getVersionName() ?: "UNKNOWN",
                instrumentedConfig,
                sdkVersion,
                apiLevel,
            )
        },
        errorHandler,
    )

    private val configEndpoint: ConfigEndpoint by configEndpoint

    override fun getConfig(): ConfigHttpResponse? = try {
        fetchConfigImpl()
    } catch (_: IOException) {
        null
    } catch (exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.RemoteConfigFetchFail, exc)
        null
    }

    override fun setInitialEtag(etag: String) {
        this.etag = etag
    }

    private var etag: String? = null

    private fun fetchConfigImpl(): ConfigHttpResponse? {
        val request = try {
            prepareRequest()
        } catch (_: IllegalArgumentException) {
            // a header OkHttp rejects must not wedge every later fetch: retry without the ETag
            etag = null
            prepareRequest()
        }
        val call = okhttpClient.value.newCall(request)
        val response = call.execute()
        return processResponse(response)
    }

    private fun prepareRequest(): Request {
        val url = configEndpoint.url
        val headers = prepareConfigRequestHeaders()
        val builder = Request.Builder().url(url)

        headers.forEach { entry ->
            builder.header(entry.key, entry.value)
        }
        val request = builder.build()
        return request
    }

    private fun processResponse(response: Response): ConfigHttpResponse? = response.use {
        if (!response.isSuccessful) {
            if (response.code == HTTP_NOT_MODIFIED) {
                updateEtag(response)
            }
            return null
        }
        val cfg = try {
            response.body?.source()?.use { src ->
                BoundedInputStream(
                    GzipSource(src).buffer().inputStream(),
                    MAX_CONFIG_SIZE_BYTES,
                    "Remote config exceeded $MAX_CONFIG_SIZE_BYTES bytes",
                ).use { stream ->
                    serializer.fromJson(stream, RemoteConfig.serializer())
                }
            }
        } catch (exc: BoundedInputStream.LimitExceededException) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigParseFail, exc)
            return null
        } catch (exc: IOException) {
            throw exc
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.RemoteConfigParseFail, exc)
            return null
        }
        // only keep the ETag once the body is read, otherwise later fetches get a 304 for a config we never stored.
        // It must always describe the last config that was read, so a missing one clears it
        etag = response.header("etag")?.takeIf(::isValidEtag)
        ConfigHttpResponse(cfg, etag)
    }

    private fun updateEtag(response: Response) {
        response.header("etag")?.let { header ->
            etag = header.takeIf(::isValidEtag)
        }
    }

    private fun prepareConfigRequestHeaders(): Map<String, String> {
        val headers = mutableMapOf(
            "Accept" to "application/json",
            "User-Agent" to "Embrace/a/" + configEndpoint.sdkVersion,
            "Content-Type" to "application/json",
            "X-EM-AID" to configEndpoint.appId,
            "X-EM-DID" to configEndpoint.deviceId,
            "Accept-Encoding" to "gzip",
        )
        etag?.let {
            headers["If-None-Match"] = it
        }
        return headers
    }

    private companion object {
        const val HTTP_NOT_MODIFIED = 304
        const val MAX_CONFIG_SIZE_BYTES = 3L * 1024L * 1024L
    }
}
