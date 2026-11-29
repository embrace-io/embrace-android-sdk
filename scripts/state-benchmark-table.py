#!/usr/bin/env python3
"""Turns the results of the state capture benchmarks into tables.

Usage: scripts/state-benchmark-table.py [--no-time] <benchmarkData.json> [<benchmarkData.json> ...]

Each file is what one run of :embrace-microbenchmark's instrumented benchmarks leaves under
embrace-microbenchmark/build/outputs/connected_android_test_additional_output/. Give one file for one table, or the
files of two runs on the same device to see how far the runs agree.

Prints three tab-separated tables: every benchmark as measured, the two ways of recording state side by side, and
what the files show of a disturbed run: a benchmark measured in spite of a warning, a pause for thermal throttling, a
wide spread of times, and, between two runs, times or allocation counts that disagree or a benchmark that only one
run has. A benchmark that failed leaves no entry in a file, so the script cannot report it. --no-time leaves every
time out, for a run on an emulator, where only the allocation counts mean anything.
"""
import json
import re
import sys

# how many times a benchmark does the thing it measures in one measured iteration
OPERATIONS = {
    "reportChanges": 50,
    "stampLogAfterChange": 50,
    "reportChangesAfterMany": 100,
}
MODES = ("v1", "journaled")


def load(path):
    with open(path, encoding="utf-8") as file:
        data = json.load(file)
    rows = []
    for benchmark in data.get("benchmarks", []):
        match = re.match(r"^((?:[A-Z][A-Z0-9-]*_)*)([a-z]\w*)\[(.*)\]$", benchmark["name"])
        if not match:
            continue
        warning, test, parameters = match.groups()
        warning = warning.rstrip("_").replace("_", ", ")
        metrics = benchmark.get("metrics", {})
        rows.append({
            "class": benchmark.get("className", "").rsplit(".", 1)[-1],
            "test": test,
            "parameters": parameters,
            "warning": warning,
            "time": metrics.get("timeNs"),
            "allocations": metrics.get("allocationCount"),
            "throttled": benchmark.get("thermalThrottleSleepSeconds", 0),
        })
    return data.get("context", {}), rows


def natural(text):
    """A sort key that orders the numbers inside a text by value, so 3-states comes before 10-states."""
    text = re.sub(r"(?<=\d),(?=\d{3})", "", text)
    return [int(piece) if piece.isdigit() else piece for piece in re.split(r"(\d+)", text)]


def number(value):
    return "" if value is None else ("%.1f" % value).rstrip("0").rstrip(".")


def per_operation(row, metric, field):
    measured = row[metric]
    return None if measured is None else measured[field] / OPERATIONS.get(row["test"], 1)


def split_mode(parameters):
    for mode in MODES:
        if parameters.startswith(mode + "-"):
            return mode, parameters[len(mode) + 1:]
    return None, parameters


def main(arguments):
    with_time = "--no-time" not in arguments
    paths = [argument for argument in arguments if not argument.startswith("--")]
    if not paths:
        sys.exit(__doc__)
    runs = [load(path) for path in paths]

    for index, (context, _) in enumerate(runs):
        build = context.get("build", {})
        print("# run %d: %s %s, Android API %s, %s" % (
            index + 1, build.get("brand", "?"), build.get("model", "?"),
            build.get("version", {}).get("sdk", "?"), paths[index]))

    print("\n# every benchmark: one row for each run")
    header = ["run", "class", "benchmark", "parameters", "operations_per_iteration"]
    if with_time:
        header += ["time_ns_min", "time_ns_median", "time_ns_median_per_operation"]
    header += ["allocations_median", "allocations_median_per_operation"]
    print("\t".join(header))
    for index, (_, rows) in enumerate(runs):
        for row in sorted(rows, key=lambda r: (r["class"], r["test"], natural(r["parameters"]))):
            line = [str(index + 1), row["class"], row["test"], row["parameters"], str(OPERATIONS.get(row["test"], 1))]
            if with_time:
                line += [number(row["time"] and row["time"]["minimum"]), number(row["time"] and row["time"]["median"]),
                         number(per_operation(row, "time", "median"))]
            line += [number(row["allocations"] and row["allocations"]["median"]),
                     number(per_operation(row, "allocations", "median"))]
            print("\t".join(line))

    print("\n# the two ways of recording state side by side, for one operation, from the first run")
    header = ["benchmark", "parameters"]
    if with_time:
        header += ["v1_time_ns", "journaled_time_ns", "journaled_over_v1_time"]
    header += ["v1_allocations", "journaled_allocations", "journaled_over_v1_allocations"]
    print("\t".join(header))
    pairs = {}
    for row in runs[0][1]:
        mode, rest = split_mode(row["parameters"])
        if mode:
            pairs.setdefault((row["test"], rest), {})[mode] = row
    for (test, rest), by_mode in sorted(pairs.items(), key=lambda item: (item[0][0], natural(item[0][1]))):
        line = [test, rest]
        for metric in (["time"] if with_time else []) + ["allocations"]:
            values = [by_mode[mode] and per_operation(by_mode[mode], metric, "median") if mode in by_mode else None
                      for mode in MODES]
            ratio = values[1] / values[0] if values[0] and values[1] is not None else None
            line += [number(values[0]), number(values[1]), "" if ratio is None else "%.2f" % ratio]
        print("\t".join(line))

    print("\n# signs of a disturbed run")
    problems = []
    for index, (_, rows) in enumerate(runs):
        for row in rows:
            name = "%s[%s]" % (row["test"], row["parameters"])
            if row["warning"]:
                problems.append("run %d: %s ran in spite of %s" % (index + 1, name, row["warning"]))
            if row["throttled"]:
                problems.append("run %d: %s slept %ss for thermal throttling" % (index + 1, name, row["throttled"]))
            if with_time and row["time"] and row["time"]["median"] > 1.5 * row["time"]["minimum"]:
                problems.append("run %d: %s has a median time more than 1.5 times its minimum" % (index + 1, name))
    first = {(r["test"], r["parameters"]): r for r in runs[0][1]}
    for index, (_, rows) in enumerate(runs[1:], start=2):
        seen = set()
        for row in rows:
            key = (row["test"], row["parameters"])
            seen.add(key)
            other = first.get(key)
            name = "%s[%s]" % key
            if other is None:
                problems.append("run %d has %s and run 1 does not" % (index, name))
                continue
            if with_time and other["time"] and row["time"]:
                low, high = sorted((other["time"]["median"], row["time"]["median"]))
                if low > 0 and high / low > 1.1:
                    problems.append("runs 1 and %d: %s median times differ by more than 10%%" % (index, name))
            if other["allocations"] and row["allocations"]:
                low, high = sorted((other["allocations"]["median"], row["allocations"]["median"]))
                if high - low > max(2, 0.02 * high):
                    problems.append("runs 1 and %d: %s allocation counts differ: %s and %s" % (
                        index, name, number(other["allocations"]["median"]), number(row["allocations"]["median"])))
        for key in sorted(set(first) - seen):
            problems.append("run 1 has %s[%s] and run %d does not" % (key[0], key[1], index))
    print("\n".join(problems) if problems else "none")


if __name__ == "__main__":
    main(sys.argv[1:])
