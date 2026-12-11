package io.embrace.android.embracesdk.internal.otel

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkFactory
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.opentelemetry.kotlin.context.CurrentContextStorage
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.context.rootContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ContextStorageSelectionTest {

    private val factories = loadOtelSdkFactories(FakeErrorHandler())
    private val kotlinFactory = factories.single(OtelSdkFactory::isKotlinSdk)
    private val javaFactory = factories.single { !it.isKotlinSdk }
    private val key = createContextKey<String>("test-key")

    @Test
    fun `kotlin factory alone confines context to the attaching thread`() {
        val storage = checkNotNull(selectContextStorage(kotlinFactory, listOf(kotlinFactory)))

        val scope = storage.attach(rootContext().set(key, "value"))
        assertEquals("value", storage.current().get(key))
        assertNull(storage.valueOnOtherThread())

        scope.detach()
        assertNull(storage.current().get(key))
    }

    @Test
    fun `kotlin factory alone restores the previous context on detach`() {
        val storage = checkNotNull(selectContextStorage(kotlinFactory, listOf(kotlinFactory)))

        val outer = storage.attach(rootContext().set(key, "outer"))
        val inner = storage.attach(rootContext().set(key, "inner"))
        assertEquals("inner", storage.current().get(key))

        inner.detach()
        assertEquals("outer", storage.current().get(key))
        outer.detach()
        assertNull(storage.current().get(key))
    }

    @Test
    fun `kotlin factory with java bundled confines context to the attaching thread`() {
        val storage = checkNotNull(selectContextStorage(kotlinFactory, factories))

        val scope = storage.attach(rootContext().set(key, "value"))
        try {
            assertEquals("value", storage.current().get(key))
            assertNull(storage.valueOnOtherThread())
        } finally {
            scope.detach()
        }
    }

    @Test
    fun `java factory keeps its own default storage`() {
        assertNull(selectContextStorage(javaFactory, factories))
        assertNull(selectContextStorage(javaFactory, listOf(javaFactory)))
    }

    private fun CurrentContextStorage.valueOnOtherThread(): String? {
        val executor = Executors.newSingleThreadExecutor()
        try {
            return executor.submit<String?> { current().get(key) }.get(1, TimeUnit.SECONDS)
        } finally {
            executor.shutdown()
        }
    }
}
