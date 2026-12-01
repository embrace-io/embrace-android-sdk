package io.embrace.android.embracesdk

import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.ErrorCode
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

@Suppress("DEPRECATION")
internal class PublicEnumAliasTest {

    @Test
    fun `deprecated SCREAMING_CASE aliases resolve to UpperCamelCase entries`() {
        listOf(
            LastRunEndState.INVALID to LastRunEndState.Invalid,
            LastRunEndState.CRASH to LastRunEndState.Crash,
            LastRunEndState.CLEAN_EXIT to LastRunEndState.CleanExit,
            PropertyScope.UserSession to PropertyScope.UserSession,
            PropertyScope.Process to PropertyScope.Process,
            PropertyScope.Permanent to PropertyScope.Permanent,
            Severity.Info to Severity.Info,
            Severity.Warning to Severity.Warning,
            Severity.Error to Severity.Error,
            AutoTerminationMode.NONE to AutoTerminationMode.None,
            AutoTerminationMode.ON_BACKGROUND to AutoTerminationMode.OnBackground,
            ErrorCode.FAILURE to ErrorCode.Failure,
            ErrorCode.USER_ABANDON to ErrorCode.UserAbandon,
            ErrorCode.UNKNOWN to ErrorCode.Unknown,
            HttpMethod.Get to HttpMethod.Get,
            HttpMethod.Head to HttpMethod.Head,
            HttpMethod.Post to HttpMethod.Post,
            HttpMethod.Put to HttpMethod.Put,
            HttpMethod.Delete to HttpMethod.Delete,
            HttpMethod.Connect to HttpMethod.Connect,
            HttpMethod.Options to HttpMethod.Options,
            HttpMethod.Trace to HttpMethod.Trace,
            HttpMethod.Patch to HttpMethod.Patch,
        ).forEach { (old, new) -> assertSame(new, old) }
    }

    @Test
    fun `deprecated aliases are static fields for binary compatibility`() {
        listOf(
            LastRunEndState::class.java to "CLEAN_EXIT",
            PropertyScope::class.java to "USER_SESSION",
            Severity::class.java to "WARNING",
            ErrorCode::class.java to "USER_ABANDON",
            HttpMethod::class.java to "OPTIONS",
        ).forEach { (clz, name) ->
            val field = clz.getField(name)
            assertSame(clz, field.type)
            assertTrue(Modifier.isStatic(field.modifiers))
        }
    }
}
