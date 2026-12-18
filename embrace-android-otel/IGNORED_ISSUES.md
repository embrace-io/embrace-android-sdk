# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## A span created with over 95 custom attributes can pass OpenTelemetry's 400 untracked

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/otel/spans/EmbraceSpanFactoryImpl.kt`,
  `EmbraceSpanImpl.populateAttributes`
- **Why ignored:** The attributes a span's start action sets, which include those set on an OpenTelemetry API span
  builder, are never cut at creation, so samplers see all of them. When they number over 95, the up to 4 attributes
  `EmbraceSpanProcessor.onStart` sets when the span starts, with the span's 300 SDK attributes and its error code
  written when it ends, take OpenTelemetry past its limit of 400, which drops some without telling anyone. A span with
  that many start attributes and its SDK attributes full is rare.
- **Reopen if:** samplers no longer need every start attribute, or spans created with near 100 attributes become
  common.
