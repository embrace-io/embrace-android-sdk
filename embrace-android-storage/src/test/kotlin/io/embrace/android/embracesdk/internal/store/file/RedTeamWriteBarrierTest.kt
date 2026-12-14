package io.embrace.android.embracesdk.internal.store.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Red team, C1 write barrier, cases A2-23 and A2-24.
 *
 * Belongs at
 * embrace-android-storage/src/test/kotlin/io/embrace/android/embracesdk/internal/store/file/RedTeamWriteBarrierTest.kt
 *
 * Run: ./gradlew :embrace-android-storage:testReleaseUnitTest --tests "*RedTeamWriteBarrierTest*"
 */
internal class RedTeamWriteBarrierTest {

    private val ran = mutableListOf<String>()

    /**
     * A2-23: "the first failure is rethrown once they have all run".
     */
    @Test
    fun `the first of several failures is the one rethrown, after every write ran`() {
        val barrier = WriteBarrier()
        barrier.runWhenOpen { throw IllegalStateException("first") }
        barrier.runWhenOpen { ran.add("b") }
        barrier.runWhenOpen { throw IllegalArgumentException("second") }
        barrier.runWhenOpen { ran.add("d") }

        val thrown = assertThrows(IllegalStateException::class.java) { barrier.open() }
        assertEquals("first", thrown.message)
        assertEquals(listOf("b", "d"), ran)
    }

    /**
     * A2-24: open "runs the writes it held, in the order they were requested". A write requested while open is still
     * draining must not run ahead of the held writes requested before it. Shown here on one thread, with a held write
     * that requests another; a second thread calling runWhenOpen during the drain takes the same path.
     */
    @Test
    fun `a write requested while the held writes drain runs after them`() {
        val barrier = WriteBarrier()
        barrier.runWhenOpen {
            ran.add("a")
            barrier.runWhenOpen { ran.add("c") }
        }
        barrier.runWhenOpen { ran.add("b") }

        barrier.open()

        assertEquals(listOf("a", "b", "c"), ran)
    }
}
