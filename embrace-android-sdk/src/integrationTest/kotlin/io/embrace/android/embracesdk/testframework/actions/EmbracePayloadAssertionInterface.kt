package io.embrace.android.embracesdk.testframework.actions

import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.ResourceReader
import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigHttpResponse
import io.embrace.android.embracesdk.internal.delivery.debug.DeliveryTracer
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.instance.SdkState
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.semconv.EmbAndroidAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.assertions.JsonComparator.compare
import io.embrace.android.embracesdk.testframework.assertions.JsonComparator.removeAttributes
import io.embrace.android.embracesdk.testframework.assertions.JsonComparator.sortAttributesByKey
import io.embrace.android.embracesdk.testframework.assertions.Placeholder
import io.embrace.android.embracesdk.testframework.server.FormPart
import io.embrace.android.embracesdk.testframework.server.SdkDeliveryDecoder
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeoutException

/**
 * Provides assertions that can be used in integration tests to validate the behavior of the SDK,
 * specifically in what its payload looks like.
 */
internal class EmbracePayloadAssertionInterface(
    internal val serializer: PlatformSerializer,
    private val deliveryTracer: DeliveryTracer,
    private val deliveryDecoder: SdkDeliveryDecoder?,
    private val sdkStorage: () -> SdkStorage,
    private val sdkStateSupplier: () -> SdkState,
) {

    companion object {
        private const val WAIT_TIME_MS = 10000
    }

    /**
     * The current lifecycle state of the SDK under test.
     */
    val sdkState: SdkState
        get() = sdkStateSupplier()

    /*** LOGS ***/

    /**
     * Returns the list of log payload envelopes that have been sent. If [expectedSize] is specified,
     * it will wait a maximum of 1 second for the number of payloads that exist to equal
     * to that before returning, timing out if it doesn't.
     *
     * Set [logsOrderedByTimestamp] to false if the logs in each payload envelope are all after or equal to all the logs
     * in the previously delivered payload. This is true in most cases, so we can use the log timestamps as a proxy for
     * the delivery order. But in some instances, where a payload contains log with order timestamps, this proxy
     * relationship no longer holds
     */
    internal fun getLogEnvelopes(
        expectedSize: Int,
        logsOrderedByTimestamp: Boolean = true
    ) = retrieveLogEnvelopes(expectedSize, logsOrderedByTimestamp)

    internal fun getSingleLogEnvelope() = getLogEnvelopes(1).single()

    private fun retrieveLogEnvelopes(
        expectedSize: Int,
        logsOrderedByTimestamp: Boolean,
    ): List<Envelope<LogPayload>> {
        val supplier = { checkNotNull(deliveryDecoder).getLogEnvelopes() }
        try {
            val envelopes = retrievePayload(expectedSize = expectedSize, supplier = supplier)
            if (logsOrderedByTimestamp) {
                val envelopesByType = envelopes.groupBy { it.type ?: "" }
                envelopesByType.forEach {
                    assertLogsDeliveredInOrder(it.value)
                }
            }
            return envelopes
        } catch (exc: TimeoutException) {
            val envelopes: List<Map<String, String?>> = supplier().map { envelope ->
                mapOf(
                    "type" to envelope.type,
                    "logCount" to envelope.data.logs?.size.toString(),
                    "hashCodes" to envelope.data.logs?.map { it.hashCode() }?.joinToString { ", " }
                )
            }
            throwPayloadErrMsg(expectedSize, envelopes.size, envelopes, exc)
        }
    }

    /*** ATTACHMENTS ***/

    internal fun getAttachments(expectedSize: Int) = retrieveAttachments(expectedSize)
    internal fun getSingleAttachment() = getAttachments(1).single()

    private fun retrieveAttachments(
        expectedSize: Int,
    ): List<List<FormPart>> {
        val supplier = { checkNotNull(deliveryDecoder).getAttachments() }
        try {
            return retrievePayload(expectedSize = expectedSize, supplier = supplier)
        } catch (exc: TimeoutException) {
            throwPayloadErrMsg(expectedSize, supplier().size, emptyList(), exc)
        }
    }

    /*** SESSIONS ***/

    /**
     * Returns a list of sessions that were completed by the SDK.
     *
     * Set [assertOrdering] to false when the test deliberately produces sessions with
     * out-of-order start times (e.g. clock-backwards anomaly tests).
     */
    internal fun getSessionEnvelopes(
        expectedSize: Int,
        state: ProcessState = ProcessState.Foreground,
        waitTimeMs: Int = WAIT_TIME_MS,
        assertOrdering: Boolean = true,
    ): List<Envelope<SessionPartPayload>> {
        return retrieveSessionEnvelopes(expectedSize, state, waitTimeMs, assertOrdering)
    }

    /**
     * Returns the delivered session envelopes in [state] once they contain a part with each of [sessionPartIds],
     * whatever else has been delivered, such as a part the previous process left stored when it died.
     */
    internal fun getSessionEnvelopesWithParts(
        sessionPartIds: List<String>,
        state: ProcessState = ProcessState.Foreground,
        waitTimeMs: Int = WAIT_TIME_MS,
    ): List<Envelope<SessionPartPayload>> {
        val supplier = {
            checkNotNull(deliveryDecoder).getSessionEnvelopes().filter { it.findAppState() == state }
        }
        try {
            return returnIfConditionMet(
                waitTimeMs = waitTimeMs,
                checkIntervalMs = 1,
                desiredValueSupplier = supplier,
                dataProvider = supplier,
                condition = { envelopes -> sessionPartIds.all { id -> envelopes.any { it.getSessionPartId() == id } } },
            )
        } catch (exc: TimeoutException) {
            val received = checkNotNull(deliveryDecoder).getSessionEnvelopes().map {
                "${it.getSessionPartId()} (${it.findAppState()})"
            }
            throw IllegalStateException(
                "Expected parts $sessionPartIds in $state. All received envelopes: $received.\n${deliveryTracer.generateReport()}",
                exc,
            )
        }
    }

    /**
     * Asserts a single session was completed by the SDK.
     */
    internal fun getSingleSessionEnvelope(
        state: ProcessState = ProcessState.Foreground,
    ): Envelope<SessionPartPayload> = getSessionEnvelopes(1, state).single()

    private fun retrieveSessionEnvelopes(
        expectedSize: Int, processState: ProcessState, waitTimeMs: Int, assertOrdering: Boolean,
    ): List<Envelope<SessionPartPayload>> {
        val supplier = {
            checkNotNull(deliveryDecoder).getSessionEnvelopes()
                .filter { it.findAppState() == processState }
        }
        try {
            val envelopes = retrievePayload(expectedSize, waitTimeMs, supplier)
            if (assertOrdering) assertSessionsDeliveredInOrder(envelopes)
            return envelopes
        } catch (exc: TimeoutException) {
            val envelopes = checkNotNull(deliveryDecoder).getSessionEnvelopes()
            val sessions: List<Map<String, String?>> = envelopes.map {
                mapOf(
                    "userSessionId" to it.getUserSessionId(),
                    "cleanExit" to it.findSessionPartSpan().attributes?.findAttributeValue(EmbSessionAttributes.EMB_CLEAN_EXIT),
                    "state" to it.findSessionPartSpan().attributes?.findAttributeValue(EmbSessionAttributes.EMB_STATE)
                )
            }
            throwPayloadErrMsg(expectedSize, envelopes.filter { it.findAppState() == processState }.size, sessions, exc)
        }
    }

    private fun Envelope<SessionPartPayload>.findAppState(): ProcessState {
        val attrs = findSessionPartSpan().attributes
        val state = checkNotNull(attrs?.findAttributeValue(EmbSessionAttributes.EMB_STATE)) {
            "AppState not found in session payload."
        }
        return ProcessState.entries.single { it.description == state }
    }

    /*** Config ***/

    internal fun assertConfigRequested(expectedRequests: Int) {
        val supplier = {
            checkNotNull(deliveryDecoder).getConfigRequests()
        }
        try {
            retrievePayload(expectedSize = expectedRequests, supplier = supplier)
        } catch (exc: TimeoutException) {
            throw IllegalStateException(
                "Expected $expectedRequests config requests, but got ${supplier().size}.",
                exc
            )
        }
    }

    /**
     * Returns the If-None-Match header of each config request, or null where it was not sent.
     */
    internal fun getConfigRequestEtags(): List<String?> = checkNotNull(deliveryDecoder).getConfigRequestEtags()

    /**
     * Asserts that config was persisted on disk and returns the persisted information.
     */
    internal fun readPersistedConfigResponse(): ConfigHttpResponse {
        val storageDir = sdkStorage().path(SdkDir.RemoteConfig).toFile()
        if (!storageDir.exists()) {
            throw IllegalStateException("Config storage directory does not exist.")
        }
        val responseFile = File(storageDir, PersistedConfig.CONFIG_RESPONSE_FILE_NAME)
        if (!responseFile.exists()) {
            throw IllegalStateException("Config response file does not exist.")
        }
        val etagFile = File(storageDir, PersistedConfig.ETAG_FILE_NAME)
        if (!etagFile.exists()) {
            throw IllegalStateException("Config etag file does not exist.")
        }
        val remoteConfig = readRemoteConfigFile(responseFile)
        return ConfigHttpResponse(remoteConfig, readEtagFile(etagFile))
    }

    private fun readRemoteConfigFile(file: File): RemoteConfig {
        try {
            return file.inputStream().buffered().use {
                serializer.fromJson(it, RemoteConfig.serializer())
            }
        } catch (exc: Throwable) {
            throw IllegalStateException("Failed to read remote config file.", exc)
        }
    }

    private fun readEtagFile(etagFile: File): String {
        try {
            return etagFile.readText()
        } catch (exc: Throwable) {
            throw IllegalStateException("Failed to read etag file for config.", exc)
        }
    }

    fun Envelope<SessionPartPayload>.assertDeadPartResurrected(crashData: StoredNativeCrashData?) {
        with(checkNotNull(getSessionPartSpan())) {
            assertEquals(Span.Status.Error, status)

            if (crashData != null) {
                assertEquals(checkNotNull(crashData.partEnvelope).getUserSessionId(), getUserSessionId())
                assertEquals(checkNotNull(crashData.partEnvelope).getSessionPartId(), getSessionPartId())
                assertEquals(
                    crashData.nativeCrash.nativeCrashId,
                    attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID)
                )
            } else {
                assertNull(attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))
            }
        }
    }

    fun assertNativeCrashSent(
        log: Log,
        crashData: StoredNativeCrashData,
        symbolMap: Map<String, String>,
    ) {
        assertEquals("ERROR", log.severityText)
        assertEquals("", log.body)

        val symbols = serializer.toJson(symbolMap, MapSerializer(String.serializer(), String.serializer()))
        assertEquals(crashData.nativeCrash.timestamp, log.timeUnixNano?.nanosToMillis())

        val attrs = checkNotNull(log.attributes)
        attrs.assertMatches(
            mapOf(
                EmbType.System.NativeCrash.embNativeCrashException to crashData.nativeCrash.crash,
                EmbType.System.NativeCrash.embNativeCrashSymbols to symbols,
                EmbSessionAttributes.EMB_PRIVATE_SEND_MODE to "DEFER",
                "emb.type" to "sys.android.native_crash",
            )
        )
        assertNotNull(attrs.findAttributeValue("log.record.uid"))
        assertNotNull(attrs.findAttributeValue(EmbAndroidAttributes.EMB_ANDROID_CRASH_NUMBER))
        assertEquals(crashData.nativeCrash.sessionPartId, attrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
        assertEquals(crashData.nativeCrash.userSessionId, attrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
        assertNativeCrashDoesNotExist(crashData)
    }

    fun assertNativeCrashDoesNotExist(crashData: StoredNativeCrashData) {
        waitUntilConditionMet(
            dataProvider = {
                val exists = crashData.getCrashFile(sdkStorage()).exists()
                exists
            },
            condition = { !it },
        )
    }

    private fun assertSessionsDeliveredInOrder(envelopes: List<Envelope<SessionPartPayload>>) {
        envelopes.zipWithNext { prev, next ->
            val prevEnd = prev.findSessionPartSpan().startTimeNanos ?: return@zipWithNext
            val nextEnd = next.findSessionPartSpan().startTimeNanos ?: return@zipWithNext
            assertTrue(
                "Session payloads delivered out of order. " +
                    "Previous (id=${prev.getUserSessionId()}) startTimeNanos=$prevEnd, " +
                    "next (id=${next.getUserSessionId()}) startTimeNanos=$nextEnd",
                nextEnd >= prevEnd
            )
        }
    }

    private fun assertLogsDeliveredInOrder(envelopes: List<Envelope<LogPayload>>) {
        envelopes.zipWithNext { prev, next ->
            val prevMax = prev.data.logs?.mapNotNull { it.timeUnixNano }?.maxOrNull() ?: return@zipWithNext
            val nextMax = next.data.logs?.mapNotNull { it.timeUnixNano }?.maxOrNull() ?: return@zipWithNext
            assertTrue(
                "Log payloads delivered out of order. " +
                    "Previous envelope (type=${prev.type}) max timeUnixNano=$prevMax, next (type=${next.type}) max timeUnixNano=$nextMax",
                nextMax >= prevMax
            )
        }
    }

    /*** TEST INFRA ***/

    /**
     * Validates a payload against a golden file in the test resources. If the payload does not match
     * the golden file, the assertion fails.
     */
    @OptIn(ExperimentalStdlibApi::class)
    internal inline fun <reified T : Any> validatePayloadAgainstGoldenFile(
        payload: T,
        goldenFileName: String,
        placeholders: Map<Placeholder, String> = emptyMap(),
        ignoredAttributes: Set<String> = emptySet(),
    ) {
        try {
            val observedJson = serializer.toJson(payload, kotlinx.serialization.serializer<T>())
            val expectedJson = placeholders.entries.fold(
                ResourceReader.readResourceAsText(goldenFileName)
            ) { json, (placeholder, value) ->
                json.replace(placeholder.token, value)
            }
            val result = compare(
                sortAttributesByKey(removeAttributes(JSONObject(expectedJson), ignoredAttributes)),
                sortAttributesByKey(removeAttributes(JSONObject(observedJson), ignoredAttributes)),
            )
            if (result.isNotEmpty()) {
                val msg by lazy {
                    "Request payload differed from expected JSON '$goldenFileName' due to following " +
                        "reasons: ${result.joinToString("; ")}\n" +
                        "Dump of full JSON: $observedJson"
                }
                fail(msg)
            }
        } catch (e: IOException) {
            throw IllegalStateException("Failed to validate request against golden file.", e)
        }
    }

    /**
     * Retrieves a payload that was stored in the delivery service.
     */
    private inline fun <reified T> retrievePayload(
        expectedSize: Int?,
        waitTimeMs: Int = WAIT_TIME_MS,
        supplier: () -> List<T>,
    ): List<T> {
        return when (expectedSize) {
            null -> supplier()
            else ->
                returnIfConditionMet(
                    waitTimeMs = waitTimeMs,
                    checkIntervalMs = 1,
                    desiredValueSupplier = supplier,
                    dataProvider = supplier,
                    condition = { data ->
                        data.size == expectedSize
                    },
                    errorMessageSupplier = {
                        val payloads = supplier()
                        "Timeout. Expected $expectedSize payloads, but got ${payloads.size}."
                    }
                )
        }
    }

    private fun throwPayloadErrMsg(
        expectedSize: Int,
        observedSize: Int,
        envelopes: List<Map<String, String?>>,
        exc: TimeoutException,
    ): Nothing {
        throw IllegalStateException(
            "Expected $expectedSize envelopes, but got $observedSize matching criteria. " +
                "All received envelopes: $envelopes.\n${deliveryTracer.generateReport()}", exc
        )
    }

    internal fun getPayloadTypesHeaders(): List<String> {
        return checkNotNull(deliveryDecoder).getPayloadTypesHeaders()
    }
}
