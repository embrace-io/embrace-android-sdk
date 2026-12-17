# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Libraries compiled against 9.x do not link against 10.x

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/api/DeprecatedAliases.kt`, the deprecated
  typealiases
- **Why ignored:** 10.0 is a major version. The typealiases keep source compatibility only, which is the accepted cost
  of the API rework.
- **Reopen if:** a minor or patch release breaks binary compatibility again.

## `NetworkRequestDsl.networkCaptureInfo` can only be set with the deprecated `NetworkCaptureData`

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/network/NetworkRequestDsl.kt`,
  `NetworkRequestDsl.networkCaptureInfo`;
  `src/main/kotlin/io/embrace/android/embracesdk/network/http/NetworkCaptureInfo.kt`, `NetworkCaptureInfo`
  (`@SubclassOptInRequired(InternalApi)`), and
  `src/main/kotlin/io/embrace/android/embracesdk/internal/network/http/NetworkCaptureData.kt`
- **Why ignored:** The DSL is new in 10.0, and it need not offer a non-deprecated way to build the capture info that the
  deprecated `NetworkCaptureData` builds.
- **Reopen if:** `NetworkCaptureData` is removed while the DSL still takes `NetworkCaptureInfo`.

## Deprecated aliases' `ReplaceWith` quick-fixes omit imports

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/api/DeprecatedAliases.kt`, the `ReplaceWith`
  arguments
- **Why ignored:** The IDE imports the replacement or suggests importing it.
- **Reopen if:** a quick-fix produces code that does not compile even after the IDE's import suggestion.

## `getOpenTelemetry().propagator` is a no-op and cannot be configured

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/config/OTelConfig.kt`, `OTelConfig`, which has no way to
  set a propagator
- **Why ignored:** An app that takes a remote parent extracts it from a `traceparent` header with OpenTelemetry's
  W3C trace context propagator, as `TracingApi` says: OpenTelemetry's own (`TextMapPropagator.w3cTraceContext` in
  Kotlin, `W3CTraceContextPropagator.getInstance()` in Java), not this instance's. So a no-op propagator is expected for
  the SDK's OpenTelemetry instance, before and after start: inject writes nothing and extract adds no remote context.
- **Reopen if:** the SDK's documentation tells apps to inject or extract trace context through
  `getOpenTelemetry().propagator`, or `TracingApi` stops pointing to OpenTelemetry's W3C propagator.
