# App state benchmarks

Microbenchmarks for the cost of recording app state (screen, network reachability, power saving): reporting a change, writing it to
the journal, changing the session part, stamping a log, reading a part back, and starting and ending a span.

Allocation counts are stable across devices and can be read from an emulator. Timings are only meaningful on a real device.

## Running

Run from the repository root with the device selected through `ANDROID_SERIAL` (`adb devices` lists serials). The module's tests
build as a release build, which is what must be measured.

```
ANDROID_SERIAL=<serial> ./gradlew :embrace-microbenchmark:connectedReleaseAndroidTest \
  -Pembrace.benchmark.suppressErrors= \
  "-Pandroid.testInstrumentationRunnerArguments.class=io.embrace.android.embracesdk.benchmark.AppStateBenchmarks,io.embrace.android.embracesdk.benchmark.AppStateReplayBenchmarks,io.embrace.android.embracesdk.benchmark.AppStateSpanBenchmarks"
```

- By default the module tolerates an emulator and a low battery (`EMULATOR,LOW-BATTERY`) so that runs on a build machine complete.
  Passing `-Pembrace.benchmark.suppressErrors=` (empty) turns that off, so the library refuses to measure on an unsuitable device.
  Use it for any run whose numbers are kept.
- Add `-Pembrace.abiFilters=<abi>` (for example `arm64-v8a`) to limit native builds to the device's ABI.
- For timings, use a charged, cool, idle device with battery saver off and the screen on, and repeat the run a few times to see
  how much results vary. Results are written under
  `embrace-microbenchmark/build/outputs/connected_android_test_additional_output/`; copy them out before the next run.
  Benchmarks that ran under a suppressed condition have its name as a prefix (for example `EMULATOR_`) and should be discarded.

## Which devices

At least two physical devices: one low-end (a few years old, 4 GB of memory or less) and one recent high-end device. Note each
device's model and Android version. Emulators are not useful for timings.

## Telling a sound run from a disturbed one

Before a run: the device is charged above 50% and unplugged or on a stable charger, battery saver and any performance or game mode
are off, the screen is on and unlocked, no other app is in the foreground, and the device has cooled for a few minutes after the
build installed. Then:

- Run the whole set three times in a row without touching the device.
- Discard a run if the library printed a warning or error about the device (debuggable build, emulator, low battery, thermal
  throttling, running in the background), if any result file carries a condition prefix such as `EMULATOR_`, `LOW-BATTERY_` or
  `UNLOCKED_`, or if the device got noticeably warm.
- Compare the three runs. For a sound run, each benchmark's median time differs by less than about 10% between runs, and its
  allocation count is the same. A benchmark whose medians spread by more than that is disturbed: rerun the set after letting the
  device cool.
- Where the device allows it (rooted devices only), locking the CPU clocks makes runs steadier; note whether you did.

## What to report

For each device:

- Device model, Android version, whether clocks were locked, and how many sound runs you kept.
- For every benchmark above, at 3 and at 10 states (and for each span variant): the median time in nanoseconds, the minimum time,
  and the allocation count, from each kept run.
- The raw JSON result files from `embrace-microbenchmark/build/outputs/connected_android_test_additional_output/` for every kept run,
  attached as they are.

The figures most needed are the time to report a change (`reportChange` and its `After...` variants), to stamp a log
(`stampLog...` and `stampFirstLog...`), and to change the session part (`changeSessionPart...`), at 3 and at 10 states. Also report
`startAndEndOneSpan` for `CAPTURE_OFF` beside `STATES_3` and `STATES_10`, which gives the cost the link adds to a span.

If a benchmark fails or crashes, report its name and the error rather than leaving it out.

## What is measured

`AppStateBenchmarks` and `AppStateReplayBenchmarks` run once with 3 states and once with 10. `AppStateSpanBenchmarks` runs once for
each of its four variants. While a benchmark measures the reporting thread, the worker that writes the journal is held, then flushed
between measured stretches.

| Benchmark | Measures |
| --- | --- |
| `AppStateBenchmarks.reportChange` | Reporting one change through a state's data source and the recorder, with a journal open |
| `reportChangeAfter50Changes`, `After500Changes`, `After1500Changes`, `After5000Changes` | The same in a part that already holds that many changes |
| `appendToJournalAfter50Changes`, `After500Changes`, `After1500Changes`, `After5000Changes` | One journal write on the background worker, in a part that already holds that many changes |
| `changeSessionPartWithNoStateChanged` | Changing the session part: closing the ending part's journal and opening the next |
| `changeSessionPartAfterEachStateChanged5Times` | The same when every state changed five times in the ending part |
| `stampLogPackedWhenNoStateChanged` | Stamping a log with the form used in Embrace's payload when no state changed since the last log |
| `stampLogPackedAndPlainWhenNoStateChanged` | The same, also writing the plain form for an app's own exporters |
| `stampFirstLogPackedAfterAChange`, `stampFirstLogPackedAndPlainAfterAChange` | The same for the first log after a state change |
| `readPartAfterEachStateChanged5Times` | Reading a finished part's journal back and building its change log |
| `AppStateReplayBenchmarks.reportChangeWithTheReplayQueued` | Reporting a change when an event for it goes to an app's log exporter, with the event queued on a held worker |
| `AppStateReplayBenchmarks.reportChangeWithTheReplayEventBuiltAndEmitted` | The same with the event built and emitted on the reporting thread |
| `AppStateSpanBenchmarks.startAndEndOneSpan` | Creating, starting and ending one span. Variants: `CAPTURE_OFF`, `NO_STATE`, `STATES_3`, `STATES_10` |

The `reportChangeAfter...` and `appendToJournalAfter...` benchmarks exist to check that cost does not grow with the number of
changes already in a part.

## Payload sizes

`AppStatePayloadSizeTest` (a JVM unit test in this module) measures sizes in bytes rather than time. It writes tab-separated tables
under `build/reports/app-state/`. It runs with the module's unit tests:

```
./gradlew :embrace-microbenchmark:test --tests '*AppStatePayloadSizeTest*'
```
