> AI Influence Level: [AIL 4, AI Created, Human Basic Idea](https://danielmiessler.com/blog/ai-influence-level-ail) · last judged 2026-11-28

# State capture benchmarks

The SDK can record state (network, power saving, current screen) in two ways, and these benchmarks compare them:

- **`v1`**: every session part gets one span per state, and a transition becomes an event on that span. The SDK works
  this way while `pct_app_state_enabled` is disabled.
- **`journaled`**: a single recorder serves all states, a session part's transitions go to a journal file, and the file
  becomes one span at delivery. The SDK works this way once the switch is enabled.

Byte sizes and allocation counts are the same on any hardware, so they were taken without a device. **No timing exists
yet.** This page is written for the person who takes it: which commands to run on physical devices, how to judge
whether a run can be trusted, and which numbers to send back.

## What is here

| What | Where | Needs |
| --- | --- | --- |
| Byte tables | `StateCaptureBytesTest`, a JVM test whose output goes to `embrace-microbenchmark/build/reports/state-benchmarks/` | No device: `./gradlew :embrace-microbenchmark:testReleaseUnitTest --rerun-tasks` (without the flag a cached result writes no tables) |
| Benchmarks | `StateReportingBenchmarks`, `StateChangesAfterManyBenchmarks` and `StateJournaledBenchmarks`, instrumented tests | A device for timing. On an emulator only the allocation counts are meaningful. |
| A table of a run's results | `scripts/state-benchmark-table.py` | Python 3 |

All benchmarks use the SDK's real span stack and the real code that writes and reads a session part's files. The
states are fakes named `state-0`, `state-1` and so on. The Kotlin implementation of OpenTelemetry is used throughout.

### The benchmarks

`StateReportingBenchmarks` runs each of these in both modes, with 0, 1, 3 and 10 states. The 0-state rows are a floor
to read the others against: there is no state to record, although `journaled` still opens and closes an empty journal.
`reportChanges` and `reportChangeWithIdleWorker` have nothing to do at 0 states, so those two rows are empty.

| Benchmark | What one measured iteration does |
| --- | --- |
| `changeSessionPart` | Ends one session part and starts the next, with every state unchanged |
| `changeSessionPartAfterChanges` | The same, once each state has had five transitions |
| `reportChanges` | 50 transitions of a single state |
| `reportChangeWithIdleWorker` | A single transition while the disk-writing worker is idle and allowed to run. All other benchmarks here keep that worker paused, so only the reporting thread's own work is measured. |
| `stampLog` | A single log, with every state unchanged since the previous log |
| `stampLogAfterChange` | 50 rounds of a transition followed by a log |
| `readSessionPart` | Loads a session part from its files for delivery, once each state has had five transitions |

`StateChangesAfterManyBenchmarks` runs in both modes with 3 states, starting from a session part that already holds
50, 500, 1,500 or 5,000 transitions. Since a span is capped at 2,000 events, `v1` skips `reportChangesAfterMany` at
5,000.

| Benchmark | What one measured iteration does |
| --- | --- |
| `reportChangesAfterMany` | 100 further transitions of a single state |
| `persistChange` | The disk write for a single further transition: an appended record in `journaled`, a rewrite of the state's entire span in `v1` |

`StateJournaledBenchmarks` covers `journaled` only, with 3 and 10 states, for an app that registered an OpenTelemetry
exporter of its own. One parameter says which exporter and how much it receives: `association` means sequence numbers
only, `verbose` means the values of all states as well.

| Benchmark | What one measured iteration does |
| --- | --- |
| `startAndEndSpan` | Starts and ends a single span, without an exporter and with a span exporter |
| `recordLog` | Emits a single log, without an exporter and with a log exporter |
| `reportChangeAndEmitEvent` | A single transition, the disk write of its record, and the resulting event for a log exporter |

## Running them on a device

Requirements: a physical device with USB debugging enabled, a checkout at the commit being measured, and a working
build as described in `AGENTS.md`. Measure on two devices or more, a slow one and a recent one, because the cost on
weak hardware is the figure that matters.

Prepare each device:

- Charged above half, or on a charger that keeps it there.
- Cool, out of the sun and out of a case, with the screen on and unlocked.
- In airplane mode, with nothing else in the foreground and no update or backup under way.

Run all three classes. The build is a release build, which the module's configuration already sets:

```bash
ANDROID_SERIAL=<serial> ./gradlew :embrace-microbenchmark:connectedReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.embrace.android.embracesdk.benchmark.StateReportingBenchmarks,io.embrace.android.embracesdk.benchmark.StateChangesAfterManyBenchmarks,io.embrace.android.embracesdk.benchmark.StateJournaledBenchmarks \
  -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR
```

The final argument overrides the module default, which would also tolerate a low battery. With the override a low
battery aborts the run rather than producing meaningless numbers.

Roughly ninety benchmarks run, so budget up to an hour per device. The output is a JSON file whose name ends in
`benchmarkData.json`, under
`embrace-microbenchmark/build/outputs/connected_android_test_additional_output/releaseAndroidTest/connected/<device>/`.
Copy it elsewhere straight away, because the following run overwrites it.

**Run the whole thing twice on each device**, one run after the other, and keep both files.

To run a part of it, give one class, or add `-Pandroid.testInstrumentationRunnerArguments.stateBenchmarkStates=3,10`
to keep `StateReportingBenchmarks` to those numbers of states.

## Judging whether a run can be trusted

```bash
scripts/state-benchmark-table.py <first run's json> <second run's json>
```

The script's final table lists what it can detect of the points below, or prints `none`. It cannot see a benchmark
that failed, since a failure leaves no entry in the file, so check the Gradle output for that. Trust a run only if every
point is true:

- **All benchmarks passed.** One fails when the SDK logged an internal error during it, which invalidates its numbers.
- **No warning prefixes.** When the benchmark library measures under conditions that distort timing, it prepends a
  marker such as `LOW-BATTERY_` to the benchmark name.
- **No thermal throttling pauses.** The library records the seconds it paused for the device to cool down. Any pause
  means the device ran hot: cool it and repeat.
- **Median time at most 1.5 times the minimum, per benchmark, within a run.** A wider spread points to other work
  competing for the processor.
- **Median times of the two runs within 10% of each other, per benchmark.**
- **Matching allocation counts across the two runs**, and similar counts on other devices and on an emulator. Speed has
  no effect on them, so a large difference indicates a different build or code path rather than slow hardware.

Repeat whatever fails a point. If a device never produces a trustworthy run, report that and exclude the device.

## What to report

For each device:

- **Device details:** model, chipset, Android version, and whether it was charging.
- **Commit hash** of the build that was measured.
- **The two JSON files**, unmodified.
- **The first two tables printed by the script** for those files: all benchmarks as measured, then `v1` next to
  `journaled`.
- **The three key timings, for both modes, with 3 and with 10 states:** reporting a single transition
  (`reportChanges` divided down to a single transition, plus `reportChangeWithIdleWorker`), stamping a single log
  (`stampLog`), and switching session parts (`changeSessionPart`).
- **Growth with history:** `reportChangesAfterMany` and `persistChange` at 50, 500, 1,500 and 5,000 prior
  transitions, for both modes. `v1` has no `reportChangesAfterMany` figure at 5,000.
- **Everything the script flagged as suspect**, and which runs were repeated as a result.

Give timings in nanoseconds exactly as measured, minimum and median. Never average over devices.
