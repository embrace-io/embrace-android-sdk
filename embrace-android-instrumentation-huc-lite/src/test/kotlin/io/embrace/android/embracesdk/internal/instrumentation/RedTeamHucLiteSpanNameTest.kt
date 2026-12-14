package io.embrace.android.embracesdk.internal.instrumentation

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeHttpsURLConnection
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeURLStreamHandler
import io.embrace.android.embracesdk.fakes.behavior.FakeNetworkBehavior
import io.embrace.android.embracesdk.internal.network.logging.EmbraceDomainCountLimiter
import io.opentelemetry.kotlin.semconv.UrlAttributes
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URL

internal class RedTeamHucLiteSpanNameTest {

    // FINDING: HucLiteDataSource span name uses unmodified connection.url.path instead of modified/stripped info.url path
    @Test
    fun `finding - span name reflects HttpRequestInfoModifier redacted path`() {
        val destination = FakeTelemetryDestination()
        val clock = FakeClock(1000L)
        val args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                networkBehavior = FakeNetworkBehavior(
                    domainCountLimiter = EmbraceDomainCountLimiter(defaultLimitSupplier = { 10 }, domainLimitsSupplier = { emptyMap() }),
                ),
            ),
            destination = destination,
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            clock = clock,
            telemetryService = FakeInternalTelemetryService(),
        ).apply {
            httpRequestInfoModifierChain.add { info ->
                info.url = "https://example.com/users/{id}/profile"
            }
        }
        val dataSource = HucLiteDataSource(
            args = args,
            streamHandlerFactoryFieldProvider = { null },
            factoryInstaller = {},
            httpsHandlerClassProvider = { FakeURLStreamHandler::class.java },
        )
        val conn = FakeHttpsURLConnection(URL("https://example.com/users/secret-user-42/profile?token=abc"))
        val requestData = checkNotNull(dataSource.createRequestData(conn, clock))
        requestData.startRequest()
        requestData.completeRequest(200)

        val span = destination.createdSpans.single()
        assertEquals("https://example.com/users/{id}/profile", span.attributes[UrlAttributes.URL_FULL])
        assertEquals("GET /users/{id}/profile", span.name)
    }
}
