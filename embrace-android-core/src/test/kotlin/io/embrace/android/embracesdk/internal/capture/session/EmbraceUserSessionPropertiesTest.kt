package io.embrace.android.embracesdk.internal.capture.session

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.behavior.FakeUserSessionBehavior
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val MAX_SESSION_PROPERTIES_FROM_CONFIG = 5
private const val MAX_SESSION_PROPERTIES_DEFAULT = 10

internal class EmbraceUserSessionPropertiesTest {

    companion object {
        private const val KEY_VALID = "abc"
        private const val VALUE_VALID = "def"
    }

    private lateinit var store: FakePersistedSdkStateStore
    private lateinit var props: EmbraceUserSessionProperties
    private lateinit var configService: FakeConfigService
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var telemetryService: FakeInternalTelemetryService

    @Before
    fun setUp() {
        store = FakePersistedSdkStateStore()

        configService = FakeConfigService(
            sessionBehavior = FakeUserSessionBehavior(MAX_SESSION_PROPERTIES_DEFAULT),
        )
        destination = FakeTelemetryDestination()
        telemetryService = FakeInternalTelemetryService()
        props = EmbraceUserSessionProperties(
            stateStore(),
            configService,
            destination,
            telemetryService,
        )
    }

    private fun stateStore() = store

    @Test
    fun `Add user session property with no error when maxSessionProperties is absent`() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession))
        assertEquals(1, props.get().size.toLong())
    }

    @Test
    fun addProperty() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession))
        assertEquals(1, props.get().size.toLong())
        assertEquals(VALUE_VALID, props.get()[KEY_VALID])

        // user session property should not have been persisted
        val sessionProperties2 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertTrue(sessionProperties2.get().isEmpty())
    }

    @Test
    fun addPropertyInvalidValue() {
        assertTrue(props.get().isEmpty())
    }

    @Test
    fun addPropertyPermanent() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Permanent))
        assertEquals(1, props.get().size.toLong())
        assertEquals(VALUE_VALID, props.get()[KEY_VALID])
        // left to the batch, which writes once for every property set within its delay
        assertEquals(1, store.updateCount)
        assertEquals(0, store.writeSoonCount)

        // re-adding it unchanged writes nothing
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Permanent))
        assertEquals(1, store.updateCount)
        assertEquals(0, store.writeSoonCount)

        // permanent property should have been persisted
        val sessionProperties2 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertEquals(1, sessionProperties2.get().size.toLong())
        assertEquals(VALUE_VALID, sessionProperties2.get()[KEY_VALID])

        // change property to be not permanent
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession))

        // permanent property should no longer have been persisted
        val sessionProperties3 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertTrue(sessionProperties3.get().isEmpty())
    }

    @Test
    fun `process property survives session clear`() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process))
        assertEquals(1, props.get().size.toLong())

        props.onUserSessionEnded()

        assertEquals(1, props.get().size.toLong())
        assertEquals(VALUE_VALID, props.get()[KEY_VALID])
    }

    @Test
    fun `process property is not persisted to disk`() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process))
        assertEquals(1, props.get().size.toLong())
        assertEquals(0, store.updateCount)

        // fresh instance with same store — process prop must be absent
        val props2 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertTrue(props2.get().isEmpty())
    }

    @Test
    fun `session property is cleared but process property is not`() {
        props.add("sessionKey", "sv", PropertyScope.UserSession)
        props.add("processKey", "pv", PropertyScope.Process)
        assertEquals(2, props.get().size.toLong())

        props.onUserSessionEnded()

        assertEquals(1, props.get().size.toLong())
        assertEquals("pv", props.get()["processKey"])
        assertFalse(props.get().containsKey("sessionKey"))
    }

    @Test
    fun `addPropsForNewSessionPartSpan includes all scopes`() {
        props.add("permKey", "permVal", PropertyScope.Permanent)
        props.add("procKey", "procVal", PropertyScope.Process)
        props.add("sessKey", "sessVal", PropertyScope.UserSession)

        destination.attributes.clear()
        props.addPropsForNewSessionPartSpan()

        val keys = destination.attributes.keys.map { it.removePrefix("emb.properties.") }
        assertTrue("permanent prop missing", keys.contains("permKey"))
        assertTrue("process prop missing", keys.contains("procKey"))
        assertTrue("session prop missing", keys.contains("sessKey"))
    }

    @Test
    fun `key moves from process scope to session scope`() {
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process)

        // move to session scope
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession)

        // after clear, key should be gone (was moved to session scope)
        props.onUserSessionEnded()
        assertFalse(props.get().containsKey(KEY_VALID))
    }

    @Test
    fun `key moves from session scope to process scope`() {
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession)

        // move to process scope
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process)

        // after clear, key should still be present (was moved to process scope)
        props.onUserSessionEnded()
        assertEquals(VALUE_VALID, props.get()[KEY_VALID])
    }

    @Test
    fun `key moves from permanent to process scope removes from disk`() {
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.Permanent)

        // verify persisted
        val props2 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertEquals(1, props2.get().size.toLong())

        // move to process scope
        props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process)

        // disk store should no longer have the key
        val props3 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertTrue(props3.get().isEmpty())
    }

    @Test
    @Throws(InterruptedException::class)
    fun addPropertyFromMultipleThreads() {
        val expected: MutableMap<String, String> = HashMap()
        val properties = ArrayList<String>()
        var key: String
        for (i in 0 until MAX_SESSION_PROPERTIES_DEFAULT) {
            key = "prop$i"
            properties.add(key)
            expected[key] = VALUE_VALID
        }
        val startSignal = CountDownLatch(1)
        val doneSignal = CountDownLatch(properties.size)
        for (property in properties) {
            // start workers that will all add a fragment each
            Thread(AddPropertyWorker(startSignal, doneSignal, props, property)).start()
        }
        startSignal.countDown()
        // wait for all the workers to finish
        doneSignal.await()
        assertEquals(properties.size.toLong(), props.get().size.toLong())
        assertEquals(expected, props.get())
    }

    internal class AddPropertyWorker(
        private val startSignal: CountDownLatch,
        private val doneSignal: CountDownLatch,
        private val properties: EmbraceUserSessionProperties,
        private val property: String,
    ) : Runnable {
        override fun run() {
            try {
                startSignal.await()
                assertTrue(properties.add(property, VALUE_VALID, PropertyScope.UserSession))
                doneSignal.countDown()
            } catch (ex: InterruptedException) {
                Assert.fail("worker thread died")
            }
        }
    }

    @Test
    fun addPropertyTooManyWithDefaultMax() {
        var scope = PropertyScope.Permanent
        for (i in 0 until MAX_SESSION_PROPERTIES_DEFAULT) {
            // cycle through all three scopes for more realistic coverage
            val currentScope = when (i % 3) {
                0 -> PropertyScope.Permanent
                1 -> PropertyScope.Process
                else -> PropertyScope.UserSession
            }
            assertTrue(props.add("prop$i", VALUE_VALID, currentScope))
            scope = currentScope
        }
        assertFalse(
            "should not be able to add new key when limit is hit",
            props.add("propPermNew", VALUE_VALID, PropertyScope.Permanent),
        )
        assertFalse(
            "should not be able to add new key when limit is hit",
            props.add("propTempNew", VALUE_VALID, PropertyScope.UserSession),
        )

        // Verify telemetry tracked for dropped properties
        assertEquals(2, telemetryService.appliedLimits.size)
        assertEquals("session_property", telemetryService.appliedLimits[0].first)
        assertEquals(AppliedLimitType.Drop, telemetryService.appliedLimits[0].second)
        assertEquals("session_property", telemetryService.appliedLimits[1].first)
        assertEquals(AppliedLimitType.Drop, telemetryService.appliedLimits[1].second)

        val otherValue = "other"
        assertTrue(
            "should be able to update key when properties are full",
            props.add("prop0", otherValue, PropertyScope.Permanent),
        )
        assertEquals(
            "property was updated",
            otherValue,
            props.get()["prop0"],
        )
        assertTrue(props.remove("prop0"))
        assertTrue(
            "can add key once one was deleted",
            props.add("prop11", VALUE_VALID, scope),
        )
    }

    @Test
    fun addPropertyTooManyWithRemoteConfigMax() {
        configService.sessionBehavior = FakeUserSessionBehavior(maxUserSessionProperties = MAX_SESSION_PROPERTIES_FROM_CONFIG)
        props = EmbraceUserSessionProperties(stateStore(), configService, destination, telemetryService)
        var scope = PropertyScope.Permanent
        for (i in 0 until MAX_SESSION_PROPERTIES_FROM_CONFIG) {
            val currentScope = if (i % 2 == 0) PropertyScope.Permanent else PropertyScope.UserSession
            assertTrue(props.add("prop$i", VALUE_VALID, currentScope))
            scope = currentScope
        }
        assertFalse(
            "should not be able to add new key when limit is hit",
            props.add("propPermNew", VALUE_VALID, PropertyScope.Permanent),
        )
        assertFalse(
            "should not be able to add new key when limit is hit",
            props.add("propTempNew", VALUE_VALID, PropertyScope.UserSession),
        )
        val otherValue = "other"
        assertTrue(
            "should be able to update key when properties are full",
            props.add("prop0", otherValue, PropertyScope.Permanent),
        )
        assertEquals(
            "property was updated",
            otherValue,
            props.get()["prop0"],
        )
        assertTrue(props.remove("prop0"))
        assertTrue(
            "can add key once one was deleted",
            props.add("prop11", VALUE_VALID, scope),
        )
    }

    @Test
    fun removeProperty() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.UserSession))
        assertTrue(props.remove(KEY_VALID))
        assertTrue(props.get().isEmpty())
    }

    @Test
    fun removePropertyPermanent() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Permanent))

        // permanent property should have been persisted
        val sessionProperties2 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertEquals(1, sessionProperties2.get().size.toLong())
        assertTrue(props.remove(KEY_VALID))
        assertTrue(props.get().isEmpty())

        // permanent property should have been removed
        val sessionProperties3 =
            EmbraceUserSessionProperties(stateStore(), configService, destination, FakeInternalTelemetryService())
        assertTrue(sessionProperties3.get().isEmpty())
    }

    @Test
    fun removePropertyProcess() {
        assertTrue(props.add(KEY_VALID, VALUE_VALID, PropertyScope.Process))
        assertTrue(props.remove(KEY_VALID))
        assertTrue(props.get().isEmpty())
    }

    @Test
    fun removePropertyInvalidKey() {
        assertFalse(props.remove(""))
    }

    @Test
    fun removePropertyDoesNotExist() {
        assertFalse(props.remove(KEY_VALID))
    }

    @Test
    fun removePropertyLongKey() {
        val longKey = "a".repeat(129)
        assertTrue(props.add(longKey, VALUE_VALID, PropertyScope.UserSession))
        assertTrue(props.remove(longKey))
        assertTrue(props.get().isEmpty())
    }

    @Test
    fun `permanent properties can be accessed concurrently`() {
        // Add permanent and process properties
        repeat(3) { i ->
            props.add("perm$i", "value$i", PropertyScope.Permanent)
        }
        repeat(2) { i ->
            props.add("proc$i", "value$i", PropertyScope.Process)
        }

        val iterations = 100
        val errors = AtomicInteger(0)
        val latch = CountDownLatch(2)

        val apiCaller = Thread {
            repeat(iterations) {
                try {
                    props.addPropsForNewSessionPartSpan()
                } catch (e: ConcurrentModificationException) {
                    errors.incrementAndGet()
                }
            }
            latch.countDown()
        }

        val internalCaller = Thread {
            repeat(iterations) { i ->
                try {
                    props.add("dynamic$i", "val$i", PropertyScope.Permanent)
                    props.add("dynProc$i", "val$i", PropertyScope.Process)
                    props.remove("dynamic$i")
                    props.remove("dynProc$i")
                } catch (e: ConcurrentModificationException) {
                    errors.incrementAndGet()
                }
            }
            latch.countDown()
        }

        apiCaller.start()
        internalCaller.start()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals("ConcurrentModificationException detected", 0, errors.get())
    }
}
