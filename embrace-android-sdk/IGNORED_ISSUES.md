# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## The pre-start span buffer holds more calls than a session part's custom span budget

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/instance/BufferingSdkInstance.kt`,
  `MAX_BUFFERED_SPAN_CALLS`
- **Why ignored:** Buffering more leaves room to raise the span limit, or for calls that are rejected not to take a
  slot. Calls past the budget are dropped anyway, so the cost is a little wasted work in an app-controlled flow.
- **Reopen if:** buffered calls cost noticeable memory or startup time.

## The baseline profile lags the code between releases

- **Where:** `src/main/baseline-prof.txt`
- **Why ignored:** Baseline profiles are regenerated just before a release or a performance benchmark, so rules that
  name changed or removed code, or miss new code, are expected in between.
- **Reopen if:** a minor or major release ships with a profile that was not regenerated for it.

## `getOpenTelemetry().propagator` is a no-op and cannot be configured

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/api/delegate/LateBindingOpenTelemetry.kt`,
  `LateBindingOpenTelemetry.propagator`, backed by the instance `createSdkOtelInstance` builds in embrace-android-otel
- **Why ignored:** An app that takes a remote parent extracts it from a `traceparent` header with OpenTelemetry's
  W3C trace context propagator, as `TracingApi` says: OpenTelemetry's own (`TextMapPropagator.w3cTraceContext` in
  Kotlin, `W3CTraceContextPropagator.getInstance()` in Java), not this instance's. So a no-op propagator is expected for
  the SDK's OpenTelemetry instance, before and after start: inject writes nothing and extract adds no remote context.
- **Reopen if:** the SDK's documentation tells apps to inject or extract trace context through
  `getOpenTelemetry().propagator`, or `TracingApi` stops pointing to OpenTelemetry's W3C propagator.

## A Java caller passing null for a non-null public API parameter gets a `NullPointerException` from `Embrace`

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/Embrace.kt`, `Embrace`, whose `SdkApi` delegation runs
  Kotlin's parameter null checks before `SdkApiDispatcher` can guard the call
- **Why ignored:** The public API declares these parameters non-null, so a null from Java breaks the declared contract
  and should be flagged. It is a caller error the SDK does not need to handle, and Java use that breaks the contract is
  not worth optimizing for.
- **Reopen if:** the public API documents that any argument, null included, is handled without throwing.
