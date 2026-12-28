"""Validate matching Android and JVM benchmark logs and write aggregate CSV to stdout."""
import argparse
import csv
from pathlib import Path
import re
import sys

ARCHIVE_CASES = ("identity", "basic", "full", "indexed", "overview", "uncached", "hit")
DEX_CASES = ("markers", "parallel")


def require(condition, context):
    if not condition:
        raise ValueError(context)


def read_log(path, mode, runtime):
    inputs, evidence, io, times, done = {}, {}, {}, {}, set()
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line.startswith("MARKET "):
            continue
        _, record, key, *tokens = line.split()
        if record == "env":
            require(key == f"mode={mode}", line)
        elif record == "input":
            info = dict(token.split("=", 1) for token in tokens)
            require(key not in inputs and re.fullmatch(r"[0-9a-f]{64}", info["sha256"]), line)
            require(key == info["sha256"][:12], line)
            inputs[key] = info
        elif record == ("data" if mode == "archive" else "scan"):
            require(key not in evidence, line)
            evidence[key] = tokens
        elif record == "done":
            require(key not in done, line)
            done.add(key)
        elif record in ("time", "io"):
            index = (key, tokens[0])
            target = times if record == "time" else io
            require(index not in target, line)
            target[index] = {k: int(v) for k, v in (t.split("=", 1) for t in tokens[1:])}
        else:
            raise ValueError(line)
    require(inputs and done == inputs.keys() == evidence.keys(), f"Incomplete inputs in {path}")
    if mode == "archive":
        cases = ARCHIVE_CASES
    elif mode == "mixed":
        cases = ("mixed",)
    else:
        cases = DEX_CASES if runtime == "jvm" else ("markers",)
    require(times.keys() == io.keys() == {(key, case) for key in done for case in cases}, path)
    for index, row in times.items():
        expected = {"archive": (7, 31), "dex": (3, 21), "mixed": (3, 11)}
        require((row["warm"], row["n"]) == expected[mode], index)
        require(0 < row["p50ns"] <= row["p95ns"] and min(row.values()) >= 0, index)
        counts = io[index]
        require(0 <= counts["read"] <= counts["charged"] and counts["inflated"] >= 0, index)
        require(counts["mid"] >= 0 and counts["worker"] in (0, 1), index)
        if index[1] != "parallel":
            require(counts["worker"] == 0, index)
        if index[1] == "hit":
            require(not any(counts.values()), index)
    return inputs, evidence, io, times


def report(directory, mixed_only=False):
    rows = []
    inputs = None
    modes = ("mixed",) if mixed_only else ("archive", "dex")
    for mode in modes:
        reference = None
        for runtime in ("android", "jvm"):
            current, evidence, io, times = read_log(directory / f"{runtime}-{mode}.log", mode, runtime)
            if inputs is None:
                inputs = current
            require(current == inputs, "APK hashes or sizes differ")
            shared = {k: v for k, v in io.items() if k[1] != "parallel"}
            if reference is None:
                reference = evidence, shared
            require((evidence, shared) == reference, f"Result or byte counter mismatch for {mode}")
            if runtime == "jvm" and mode == "dex":
                for key in current:
                    require(io[key, "parallel"]["inflated"] == io[key, "markers"]["inflated"], key)
            for key in sorted(current):
                for case in ARCHIVE_CASES + DEX_CASES + ("mixed",):
                    if (key, case) not in times:
                        continue
                    t, b = times[key, case], io[key, case]
                    rows.append((key, runtime, case, t["warm"], t["n"], t["p50ns"], t["p95ns"],
                                 t["alloc"], t["heap"], b["read"], b["charged"], b["inflated"], b["mid"], b["worker"]))
    output = csv.writer(sys.stdout, lineterminator="\n")
    output.writerow(("sha256_prefix", "runtime", "case", "warmups", "samples", "p50_ns", "p95_ns",
                     "median_allocated_bytes", "sampled_heap_growth_bytes", "read_bytes",
                     "charged_input_bytes", "inflated_bytes", "directory_midpoint_reads", "worker_reads"))
    output.writerows(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--mixed", action="store_true", help="validate and emit only mixed DEX scans")
    args = parser.parse_args()
    report(args.directory, args.mixed)
