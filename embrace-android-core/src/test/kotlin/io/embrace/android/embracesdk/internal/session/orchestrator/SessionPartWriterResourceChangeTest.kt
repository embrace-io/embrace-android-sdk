package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Covers rewriting the metadata when the envelope resource changes. Most of the resource is fixed
 * for the lifetime of the process, but values such as the React Native bundle id can mutate, and
 * each rewrite persists the whole resource again. A change to the build's identity is written at
 * once; other resource changes are debounced.
 */
internal class SessionPartWriterResourceChangeTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val FIRST_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val SECOND_PART_ID = "cccccccccccccccccccccccccccccccc"
        private const val METADATA_FILE_NAME = "metadata.pb"
        private const val APP_VERSION = "1.0.0"
        private const val INITIAL_BUNDLE_ID = "bundle-1"
        private const val CHANGED_BUNDLE_ID = "bundle-2"
        private const val USER_ID = "my-user-id"
        private const val USER_ID_AFTER_END = "user-after-end"
        private const val SCREEN_RESOLUTION = "1080x1920"
        private const val HOSTED_BUILD_ID = "build-guid"
        private const val HOSTED_SDK_VERSION = "1.2.0"
        private const val HOSTED_PLATFORM_VERSION = "2022.3"
        private const val OTHER_EXTRA_KEY = "custom_key"
        private const val OTHER_EXTRA_VALUE = "custom-value"
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan

    private var bundleId = INITIAL_BUNDLE_ID
    private var screenResolution: String? = null
    private var hostedSdkVersion: String? = null
    private var hostedPlatformVersion: String? = null
    private var extras = emptyMap<String, String>()
    private var resourceReads = 0
    private var afterFirstRead: (() -> Unit)? = null
    private var userId = USER_ID
    private var beforeNextMetadataRead: (() -> Unit)? = null
    private val resourceListeners = mutableListOf<(EnvelopeResource) -> Unit>()

    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource {
            resourceReads++
            val resource = currentResource()
            afterFirstRead?.let {
                afterFirstRead = null
                it()
            }
            return resource
        }

        override fun add(key: String, value: String) = Unit

        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) {
            resourceListeners.add(listener)
            listener(getEnvelopeResource())
        }
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        bundleId = INITIAL_BUNDLE_ID
        screenResolution = null
        hostedSdkVersion = null
        hostedPlatformVersion = null
        extras = emptyMap()
        resourceReads = 0
        afterFirstRead = null
        userId = USER_ID
        beforeNextMetadataRead = null
        resourceListeners.clear()
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply {
            sessionPartSpan = FakeEmbraceSdkSpan().apply { start(clock.now()) }
        }
    }

    @Test
    fun `a bundle id change rewrites the metadata for the active session part without waiting out a delay`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        assertEquals(INITIAL_BUNDLE_ID, bundleIdOnDisk(FIRST_PART_ID))

        changeResource(CHANGED_BUNDLE_ID)
        executor.runCurrentlyBlocked()

        assertEquals(CHANGED_BUNDLE_ID, bundleIdOnDisk(FIRST_PART_ID))
        assertEquals(0, executor.scheduledTasksCount())
        with(checkNotNull(metadataOnDisk(FIRST_PART_ID))) {
            assertEquals(USER_SESSION_ID, user_session_id)
            assertEquals(FIRST_PART_ID, session_part_id)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `only a change to the build's identity skips the metadata write delay`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()

        screenResolution = SCREEN_RESOLUTION
        notifyResourceListeners()
        executor.runCurrentlyBlocked()
        assertNull(metadataOnDisk(FIRST_PART_ID)?.resource?.screen_resolution)
        executor.moveForwardAndRunBlocked(SessionPartWriterImpl.METADATA_WRITE_DELAY_MS)
        assertEquals(SCREEN_RESOLUTION, metadataOnDisk(FIRST_PART_ID)?.resource?.screen_resolution)

        extras = mapOf(OTHER_EXTRA_KEY to OTHER_EXTRA_VALUE)
        notifyResourceListeners()
        executor.runCurrentlyBlocked()
        assertNull(metadataOnDisk(FIRST_PART_ID)?.resource?.extras?.get(OTHER_EXTRA_KEY))
        executor.moveForwardAndRunBlocked(SessionPartWriterImpl.METADATA_WRITE_DELAY_MS)
        assertEquals(OTHER_EXTRA_VALUE, metadataOnDisk(FIRST_PART_ID)?.resource?.extras?.get(OTHER_EXTRA_KEY))

        extras = extras + (HostedBuildId.KEY_UNITY_BUILD_ID to HOSTED_BUILD_ID)
        notifyResourceListeners()
        executor.runCurrentlyBlocked()
        assertEquals(HOSTED_BUILD_ID, metadataOnDisk(FIRST_PART_ID)?.resource?.extras?.get(HostedBuildId.KEY_UNITY_BUILD_ID))

        hostedSdkVersion = HOSTED_SDK_VERSION
        notifyResourceListeners()
        executor.runCurrentlyBlocked()
        assertEquals(HOSTED_SDK_VERSION, metadataOnDisk(FIRST_PART_ID)?.resource?.hosted_sdk_version)

        hostedPlatformVersion = HOSTED_PLATFORM_VERSION
        notifyResourceListeners()
        executor.runCurrentlyBlocked()
        assertEquals(HOSTED_PLATFORM_VERSION, metadataOnDisk(FIRST_PART_ID)?.resource?.hosted_platform_version)
        assertEquals(0, executor.scheduledTasksCount())
        assertNoSdkErrors()
    }

    @Test
    fun `a resource change racing the first resource read reaches a part that ends straight away`() {
        val writer = createWriter()
        afterFirstRead = {
            changeResource(CHANGED_BUNDLE_ID)
            endPart(writer, FIRST_PART_ID)
        }
        startPart(writer, FIRST_PART_ID)
        drain()

        assertEquals(CHANGED_BUNDLE_ID, bundleIdOnDisk(FIRST_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a part keeps the user info it ended with when a write already on the worker reads a later change`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()

        changeResource(CHANGED_BUNDLE_ID)
        beforeNextMetadataRead = {
            endPart(writer, FIRST_PART_ID)
            userId = USER_ID_AFTER_END
        }
        drain()

        with(checkNotNull(metadataOnDisk(FIRST_PART_ID))) {
            assertEquals(USER_ID, user_id)
            assertEquals(CHANGED_BUNDLE_ID, resource?.react_native_bundle_id)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `a resource change carries the unchanged fields forward`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()

        repeat(3) { changeResource("bundle-change-$it") }
        drain()

        with(checkNotNull(metadataOnDisk(FIRST_PART_ID))) {
            assertEquals(APP_VERSION, resource?.app_version)
            assertEquals("bundle-change-2", resource?.react_native_bundle_id)
            assertEquals(USER_SESSION_ID, user_session_id)
            assertEquals(FIRST_PART_ID, session_part_id)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `a resource change before any session part starts writes nothing`() {
        createWriter()
        changeResource(CHANGED_BUNDLE_ID)
        drain()

        assertTrue(resourceListeners.isEmpty())
        assertEquals(emptyList<SessionPartDirectory>(), partDirs())
        assertEquals(0, resourceReads)
        assertNoSdkErrors()
    }

    @Test
    fun `no listener is registered when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        startPart(writer, FIRST_PART_ID)
        drain()
        changeResource(CHANGED_BUNDLE_ID)
        drain()

        assertTrue(resourceListeners.isEmpty())
        assertEquals(emptyList<SessionPartDirectory>(), partDirs())
        assertEquals(0, resourceReads)
        assertNoSdkErrors()
    }

    @Test
    fun `a resource change after a boundary rewrites only the newer metadata`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        endPart(writer, FIRST_PART_ID)
        startPart(writer, SECOND_PART_ID)
        drain()

        changeResource(CHANGED_BUNDLE_ID)
        drain()

        assertEquals(INITIAL_BUNDLE_ID, bundleIdOnDisk(FIRST_PART_ID))
        assertEquals(CHANGED_BUNDLE_ID, bundleIdOnDisk(SECOND_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a burst of resource changes is coalesced into one metadata write`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        assertEquals(2, resourceReads)

        repeat(3) { changeResource("bundle-2.$it") }
        drain()

        assertEquals(3, resourceReads)
        assertEquals("bundle-2.2", bundleIdOnDisk(FIRST_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `the resource listener is registered once across session parts`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        endPart(writer, FIRST_PART_ID)
        startPart(writer, SECOND_PART_ID)
        drain()

        assertEquals(1, resourceListeners.size)
        assertNoSdkErrors()
    }

    @Test
    fun `a resource change after a crash does not write`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        writer.onCrash()

        val readsBeforeChange = resourceReads
        changeResource(CHANGED_BUNDLE_ID)

        assertEquals(readsBeforeChange, resourceReads)
        assertEquals(INITIAL_BUNDLE_ID, bundleIdOnDisk(FIRST_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a rewrite into a deleted session part directory is reported`() {
        val writer = createWriter()
        startPart(writer, FIRST_PART_ID)
        drain()
        assertTrue(File(sessionsDir, dirFor(FIRST_PART_ID).dirName).deleteRecursively())

        changeResource(CHANGED_BUNDLE_ID)
        drain()

        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals("SessionMetadataWriteFail", errorHandler.sdkErrorMessages.single().msg)
    }

    private fun createWriter(enabled: Boolean = true) = SessionPartWriterImpl(
        lazy { sessionsDir },
        BackgroundWorker(executor),
        FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { enabled }) }),
        ),
        TestUuidSource(),
        clock,
        errorHandler,
        resourceSource,
        {
            beforeNextMetadataRead?.let {
                beforeNextMetadataRead = null
                it()
            }
            EnvelopeMetadata(userId = userId)
        },
        currentSessionPartSpan,
        { emptyList() },
        FakeInternalTelemetryService(),
        SpanRollup(emptyList(), errorHandler),
    )

    private fun startPart(writer: SessionPartWriter, sessionPartId: String) {
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, sessionPartId)
    }

    private fun endPart(writer: SessionPartWriter, sessionPartId: String) {
        currentSessionPartSpan.endSession(startNewSession = true)
        writer.onSessionPartEnded(sessionPartId)
    }

    private fun changeResource(newBundleId: String) {
        bundleId = newBundleId
        notifyResourceListeners()
    }

    private fun notifyResourceListeners() {
        val resource = currentResource()
        resourceListeners.forEach { listener -> listener(resource) }
    }

    private fun currentResource() = EnvelopeResource(
        appVersion = APP_VERSION,
        reactNativeBundleId = bundleId,
        screenResolution = screenResolution,
        hostedSdkVersion = hostedSdkVersion,
        hostedPlatformVersion = hostedPlatformVersion,
        extras = extras,
    )

    private fun drain() = executor.drainWrites()

    private fun partDirs(): List<SessionPartDirectory> =
        (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .sortedWith(SessionPartDirectory.comparator)

    private fun dirFor(sessionPartId: String): SessionPartDirectory =
        partDirs().single { it.sessionPartId == sessionPartId }

    private fun metadataOnDisk(sessionPartId: String): SessionMetadata? =
        File(File(sessionsDir, dirFor(sessionPartId).dirName), METADATA_FILE_NAME)
            .takeIf(File::isFile)
            ?.inputStream()
            ?.use(SessionMetadata.ADAPTER::decode)

    private fun bundleIdOnDisk(sessionPartId: String): String? =
        metadataOnDisk(sessionPartId)?.resource?.react_native_bundle_id

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }
}
