# Embrace Android SDK - Development Guide

Conventions and rules for AI coding agents and human contributors. Distilled from `CONTRIBUTING.md`, `build-logic/`,
`config/detekt/`, `.editorconfig`, module READMEs and build scripts; update this file when those change.

> **Last update**: December 22 2026.

## Project Overview

An observability SDK for Android apps, built on [OpenTelemetry](https://opentelemetry.io). It captures spans, logs,
crashes and network requests and delivers them to the Embrace backend. Published to Maven Central under `io.embrace`.

## Verifying Changes

**`./gradlew verify --continue` is the gold standard for local verification and MUST be run before declaring a change
done, pushing, or restacking.** It runs every module's `check` (compile, detekt, Android Lint, API compatibility, unit
tests, and the `embrace-android-sdk` integration tests) plus one Gradle plugin integration sanity test.

- **Do NOT run individual Gradle tasks or tests** (`:module:test`, `:module:lintDebug`, `--tests ...`). The build and
  configuration caches make unchanged modules near-instant, and task names differ between Android and JVM modules.
- `--continue` surfaces every failure in one pass instead of one Gradle run per fix.
- For changes that might affect Gradle plugin behavior, run `./gradlew build --continue` instead; it also runs every
  Gradle plugin integration test.
- On stacked branches, verify the base of the stack first so one broken commit doesn't fail every PR above it.

### Other Commands

```bash
./gradlew updateKotlinAbi                             # update public ABI dumps
CI=true ./gradlew koverXmlReport -Pembrace.coverage   # coverage (Kover only applies with CI set)
cd examples/ExampleApp && ./gradlew bundleRelease     # build the example app

scripts/macrobenchmark.sh                             # run the startup macrobenchmark and collect traces
scripts/analyse-trace.sh <trace.perfetto.gz>          # analyse one perfetto trace (--help for options)
scripts/analyse-trace-iterations.sh perf/macrobenchmark/<device>                      # one report per run
scripts/compare-trace-iterations.sh perf/macrobenchmark/<base> perf/macrobenchmark/<candidate>
```

### Environment

- `verify` needs the Android SDK (`ANDROID_HOME` or `local.properties`), JDK 21 for Gradle, and JDK 17 and 21 for the
  Gradle plugin integration tests. Locally, point `LOCAL_JAVA_17_PATH` and `LOCAL_JAVA_21_PATH` at them; CI's x64
  runners set `JAVA_HOME_17_X64` / `JAVA_HOME_21_X64`, which take precedence. Without either, `sanityTest` fails with
  "No JDK path supplied".
- Semantic-convention generation (`:embrace-android-semconv:generateEmbraceSemanticConventions`) needs the `weaver` CLI
  on `PATH` at the version `embrace-android-semconv/versions.env` pins (`WEAVER_VERSION`), from
  [weaver's releases](https://github.com/open-telemetry/weaver/releases); CI installs the same pin.

### Instrumented Tests

Instrumented tests (`src/androidTest`) run on a device or an emulator. An x86_64 emulator without KVM, running in
software, passes them too, several times slower; its timings mean nothing, so the benchmark modules still need a real
device. Locally, run what CI runs, with `-Pembrace.abiFilters` set to the emulator's ABI:

```bash
./gradlew connectedCheck -x :embrace-microbenchmark:connectedCheck -x :embrace-macrobenchmark:connectedCheck \
  -x :embrace-macrobenchmark-app:connectedCheck -Pembrace.abiFilters=x86_64
cd examples/ExampleApp && ./gradlew connectedCheck -x :app:benchmark:connectedBenchmarkAndroidTest \
  -x :app:benchmark:connectedBenchmarkOtelRegularAndroidTest   # and again with -PtestBuildType=otelRegular
```

In CI, `.github/workflows/android-emulator-tests.yml` runs these on an API 29 emulator. It runs on pull requests into
`main`; for any other branch, including one stacked on another pull request, dispatch it
(`gh workflow run android-emulator-tests.yml --ref <branch>`). Only the root project's job uploads an artifact,
`android-emulator-.-test-results`, with the connected-test reports, `emulator_logcat.log` and the SDK's `test_failure`
dumps; for an `examples/ExampleApp` failure, read the job's log.

## Build & Architecture

- Gradle Kotlin DSL with convention plugins in the `build-logic` included build: binary plugins in
  `build-logic/src/main/kotlin/io/embrace/gradle/` (IDs registered in `build-logic/build.gradle.kts`) and the remaining
  precompiled `embrace-*-conventions.gradle.kts` scripts. New modules apply a convention plugin rather than configuring
  the build directly.
- All versions live in `gradle/libs.versions.toml` and `gradle.properties`. The SDK targets an older Kotlin stdlib
  (`kotlinCoreLibrariesVersion`) than it compiles with, so check it before using recent stdlib APIs.
- Configuration cache is enabled with `problems=fail`; all build logic must be compatible.
- See `settings.gradle.kts` for modules and each module's `README.md` for its purpose. Key layering:
    - `embrace-android-sdk` is the consumer entry point and wires everything together; `embrace-android-core` is the
      main implementation and is hidden from consumers.
    - Modules applying `embrace-public-api-conventions` are the public surface: `kotlin.explicitApi()`, binary
      compatibility validation (`<module>/api/*.api`), and Dokka with warnings as errors.
    - `embrace-internal-api` is shared with Embrace's React Native/Unity/Flutter SDKs, not app developers.
    - Each `embrace-android-instrumentation-*` module captures one type of telemetry: a data source built on
      `embrace-android-instrumentation-api`, registered with the `InstrumentationRegistry`, using `SchemaType` from
      `embrace-android-instrumentation-schema` for attributes.
- `embrace-android-sdk/src/main/baseline-prof.txt` ships in the AAR and merges into consumer apps' profiles. When adding
  or removing a dependency, check whether the baseline profile generation rules need updating.

## Code Conventions

Formatting and style are enforced by detekt (`config/detekt/`, zero tolerance), `.editorconfig`,
`allWarningsAsErrors` and Android Lint; read those configs rather than relying on a copy here.

- Kotlin only. Internal code lives in `io.embrace.android.embracesdk.internal.*`; public API in non-`internal` packages.
- Prefer `internal` visibility. Mark technically-visible internal APIs with `@InternalApi`.
- Public APIs: prefer interfaces over concrete classes/constructors, and keep the surface minimal.
- Extension functions for a class live in a file named after it, `<Class>Ext.kt` (for example `ClockExt.kt`,
  `EnvelopeExt.kt`).
- **The SDK must not crash.** Program defensively; anything thrown must be caught before it reaches the consumer.
- **Concurrency**: no coroutines. Use `BackgroundWorker` (`embrace-android-infra`, wrapping
  `ScheduledExecutorService`) and `WorkerThreadPool`.
- **Dependency injection** is manual: `createRealSdkInstance` (`embrace-android-sdk`) constructs every service as a
  local. Implementations stay `internal`, exposed via top-level `create*` functions in
  `embrace-android-core/.../injection/*Factories.kt`. Test seams are nullable `SdkOverrides` fields resolved with
  `override ?: real`.
- **Payload models** (`embrace-android-payload`): immutable `data class`es with `val`s and no logic (enforced by
  detekt), annotated with `@Serializable`/`@SerialName`. Pass serializers explicitly (`Foo.serializer()`); never
  resolve them at runtime.
- JSON files have no trailing newline.
- Do not use `android.util.Pair` (forbidden import); use `kotlin.Pair`.
- Do not bump Compose past 1.0.5 (`getAllSemanticsNodes` changed in 1.6+). Other pinned versions are explained by
  comments in `libs.versions.toml`.

### Mandatory Change Requirements

- Keep PRs under ~500 changed lines unless absolutely unavoidable.
- Consolidate tests into existing ones rather than adding parallel test cases.
- Do not change the public API without prior agreement.
- Implement `AutoCloseable`, not a bare `fun close()` or `java.io.Closeable`.
- Prefer `@Volatile` over atomics when sufficient; prefer avoiding locks on the public API hot path unless necessary.
- No import aliases (`import … as …`).
- No `/* STATE */`-style marker comments in tests; put the state in the test name.
- Do not hardcode defaults to paper over nullability; trace where the value really comes from.

## Testing

- JUnit 4, Robolectric, OkHttp MockWebServer. Test classes are `internal`, with backtick-quoted descriptive names and
  `lateinit var` + `@Before` setup.
- **Prefer fakes over mocks**; use MockK only when unavoidable. Fakes are named `Fake*` and live in
  `embrace-android-*-fakes` (module-specific), `embrace-test-fakes` (cross-cutting, including `TestInitServices` and
  `TestOtelStack` for pre-start services and a real OTel stack), or a module's own `src/test/.../fakes/`. Shared
  utilities live in `embrace-test-common`.
- **Unit tests**: `src/test/kotlin/` in each module.
- **SDK integration tests**: `embrace-android-sdk/src/integrationTest/kotlin/`. They use `SdkIntegrationTestRule` to
  boot the full SDK with fake time, config and delivery; cases live in `testcases/` and `testcases/features/`.
- **Gradle plugin integration tests**: `embrace-gradle-plugin-integration-tests`, using Gradle TestKit (supports remote
  JVM debugging; see its README). `sanityTest` runs in `verify`; the full suite runs in `build`.

### Integration-Test Flake Patterns

Check for these when a test is flaky, and avoid them in new tests. A golden-file failure ends with
`Dump of full JSON:` and the observed payload; read it before theorising about what is extra.

1. **Asserting delivery order against telemetry content.** Delivery order comes from `StoredTelemetryComparator` over
   stored metadata (`envelopeType → timestamp → uuid → complete`), but `assertSessionsDeliveredInOrder` /
   `assertLogsDeliveredInOrder` check values inside the telemetry. These agree for live sessions but not for
   resurrected or bulk-delivered payloads, whose re-stored metadata keeps the original timestamp. Pass
   `getSessionEnvelopes(n, assertOrdering = false)` / `getLogEnvelopes(n, logsOrderedByTimestamp = false)` and look
   payloads up by content; don't force clock gaps. Payloads stored at the same fake-clock instant tie-break on a
   seeded-random `uuid`, so never assert their arrival index; match them by a content key.
2. **Real workers with no synchronization barrier.** `runTest` doesn't drain workers between the action and the
   assertions, so real async work (especially `PeriodicCacheWorker`, ticking every ~2s of wall-clock time) races the
   assertions and crash teardown. Fake the relevant `Worker.Background` workers and set
   `getFakedWorkerExecutor(worker).blockingMode = false` so tasks run inline, on the thread that submits them. A real
   thread that submits to a faked worker runs its task itself, so keep real threads away from faked workers where the
   order between them matters, and don't switch blocking mode off while a real thread submits: a task submitted then
   runs ahead of those still waiting. Launches start as an install that has launched before, so the prefs migration's own
   thread doesn't write through faked workers; pass `firstInstall = true` to `EmbraceSetupInterface` to test a first
   install.
3. **Real timers reading fake-clock timestamps.** `BlockedThreadDetector` ticks on a real timer but reads the fake
   clock, so a `FakeClock` jump while the main looper is paused can produce a spurious `emb-thread-blockage` span. It is
   off unless a test passes `threadBlockageWatchdogThread`. For optional services with a supplier seam, a supplier
   returning `null` means "disabled", not "use the real implementation".

## Ignored Issues

A module may keep an `IGNORED_ISSUES.md` at its root: issues that are known and deliberately left unfixed, because
they are too minor, the fix costs more than the issue, or the behavior is intended.

- **When reviewing or auditing**, read the `IGNORED_ISSUES.md` of each module the change or audit touches, and no
  others. Do not raise an issue listed there unless something its reason rests on has changed: the code it names, how
  severe it is or what reaches it (a new caller, a new configuration, a public API), or the circumstance its entry
  says would reopen it. When you do raise one, name the entry and say what changed.
- **A variant is a new issue.** Another trigger, a wider impact or a deeper cause of a listed issue is reported as
  usual, naming the entry it is related to.
- **When an issue is decided not to be fixed**, add it to its module's `IGNORED_ISSUES.md`, creating the file if
  there is none. An issue whose code spans modules is listed in each of them. Remove an entry when the issue is
  fixed or the code it names is gone.
- **Each entry is short**, so a review can read the file whole: a heading naming the issue in one line, then where it
  is (file and class or function, never a line number alone), why it is left, and what would reopen it.
- **Not for security issues.** Report those privately to the maintainers. This repository is public, so write each
  entry to stand on its own, with no links to internal tools or documents.

```markdown
## `Foo.bar` drops updates that race a listener being added

- **Where:** `src/main/kotlin/.../Foo.kt`, `Foo.addListener`
- **Why ignored:** Only reachable when a listener is added after start, which nothing in the SDK does.
- **Reopen if:** anything adds a listener after the SDK has started.
```

## PR Guidelines

See `CONTRIBUTING.md`. In short: a stated goal and detailed description (`Goal` and `Testing` sections in the
template), tests and docs where applicable, passing CI, one project-member approval.
