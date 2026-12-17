package io.embrace.android.embracesdk

import org.junit.Assert.assertNull
import org.junit.Test

internal class RedTeamJavaNullArgumentTest {

    @Test
    fun `a Java caller passing null for a non-null parameter gets no exception from the public API`() {
        // A Java caller can pass null where Kotlin declares String; reflection does what javac allows.
        val method = Embrace::class.java.getMethod("addBreadcrumb", String::class.java)
        val thrown = runCatching { method.invoke(Embrace, null) }.exceptionOrNull()?.cause
        assertNull("addBreadcrumb(null) threw $thrown", thrown)
    }
}
