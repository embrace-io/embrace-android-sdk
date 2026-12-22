package io.embrace.android.embracesdk.internal.api

import android.app.Application
import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.NoopEmbraceInternalInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.concurrent.thread

internal class ForwardingInternalInterfaceTest {

    private val firstCalls = mutableListOf<String>()
    private val secondCalls = mutableListOf<String>()
    private lateinit var first: EmbraceInternalInterface
    private lateinit var second: EmbraceInternalInterface

    @Before
    fun setUp() {
        first = recorder(firstCalls)
        second = recorder(secondCalls)
        EmbraceInternalApi.delegate = first
    }

    @After
    fun tearDown() {
        EmbraceInternalApi.delegate = NoopEmbraceInternalInterface
    }

    @Test
    fun `held internal interface follows the delegate`() {
        val held = EmbraceInternalApi.internalInterface
        val methods = EmbraceInternalInterface::class.java.methods
        val expected = methods.map { it.name }.sorted()

        methods.forEach { it.invoke(held, *args(it)) }
        assertEquals(expected, firstCalls.sorted())
        assertEquals(emptyList<String>(), secondCalls)

        firstCalls.clear()
        EmbraceInternalApi.delegate = second
        methods.forEach { it.invoke(held, *args(it)) }
        assertEquals(emptyList<String>(), firstCalls)
        assertEquals(expected, secondCalls.sorted())
    }

    @Test
    fun `held internal interface forwards every call while the delegate is swapped concurrently`() {
        val held = EmbraceInternalApi.internalInterface
        val iterations = 1000
        val failures = mutableListOf<Throwable>()

        val swapper = thread {
            repeat(iterations) { i -> EmbraceInternalApi.delegate = if (i % 2 == 0) second else first }
        }
        val caller = thread {
            runCatching {
                repeat(iterations) {
                    held.isNetworkSpanForwardingEnabled()
                    held.addEnvelopeResource("key", "value")
                    held.setHostedSdkVersion("1.0")
                }
            }.onFailure { synchronized(failures) { failures += it } }
        }
        swapper.join()
        caller.join()

        assertEquals(emptyList<Throwable>(), failures)
        assertEquals(iterations * 3, firstCalls.size + secondCalls.size)
    }

    private fun args(method: Method): Array<Any> = method.parameterTypes.map {
        when (it) {
            Context::class.java -> Application()
            Long::class.javaObjectType -> 0L
            else -> "value"
        }
    }.toTypedArray()

    private fun recorder(calls: MutableList<String>): EmbraceInternalInterface = Proxy.newProxyInstance(
        EmbraceInternalInterface::class.java.classLoader,
        arrayOf(EmbraceInternalInterface::class.java),
    ) { _, method, _ ->
        calls += method.name
        if (method.returnType == Boolean::class.javaPrimitiveType) false else null
    } as EmbraceInternalInterface
}
