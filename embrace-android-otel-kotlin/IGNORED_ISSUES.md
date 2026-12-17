# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## The default thread-local context storage mishandles out-of-order or cross-thread detach

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/otel/kotlin/KotlinOtelSdkFactory.kt`,
  `createDefaultContextStorage`, which uses opentelemetry-kotlin's `createThreadLocalCurrentContextStorage`
- **Why ignored:** It happens only when the OTel API is misused: detaching a scope twice, out of order, or on another
  thread.
- **Reopen if:** the SDK's own code, or a supported integration, detaches that way.
