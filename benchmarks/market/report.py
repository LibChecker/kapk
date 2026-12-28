"""Validate matching Android and JVM benchmark logs and write aggregate CSV to stdout."""
import argparse
import csv
from pathlib import Path
import re
import sys

CASES = ("identity", "basic", "full", "overview", "uncached", "hit", "markers")


def require(condition, context):
    if not condition:
        raise ValueError(context)


def read_log(path, mode):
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
    cases = CASES[:-1] if mode == "archive" else CASES[-1:]
    require(times.keys() == io.keys() == {(key, case) for key in done for case in cases}, path)
    for index, row in times.items():
        require((row["warm"], row["n"]) == ((7, 31) if mode == "archive" else (3, 21)), index)
        require(0 < row["p50ns"] <= row["p95ns"] and min(row.values()) >= 0, index)
        counts = io[index]
        require(0 <= counts["read"] <= counts["charged"] and counts["inflated"] >= 0, index)
        if index[1] == "hit":
            require(not any(counts.values()), index)
    return inputs, evidence, io, times


def report(directory):
    rows = []
    inputs = None
    for mode in ("archive", "dex"):
        reference = None
        for runtime in ("android", "jvm"):
            current, evidence, io, times = read_log(directory / f"{runtime}-{mode}.log", mode)
            if inputs is None:
                inputs = current
            require(current == inputs, "APK hashes or sizes differ")
            if reference is None:
                reference = evidence, io
            require((evidence, io) == reference, f"Result or byte counter mismatch for {mode}")
            for key in sorted(current):
                for case in CASES:
                    if (key, case) not in times:
                        continue
                    t, b = times[key, case], io[key, case]
                    rows.append((key, runtime, case, t["warm"], t["n"], t["p50ns"], t["p95ns"],
                                 t["alloc"], t["heap"], b["read"], b["charged"], b["inflated"]))
    output = csv.writer(sys.stdout, lineterminator="\n")
    output.writerow(("sha256_prefix", "runtime", "case", "warmups", "samples", "p50_ns", "p95_ns",
                     "median_allocated_bytes", "sampled_heap_growth_bytes", "read_bytes",
                     "charged_input_bytes", "inflated_bytes"))
    output.writerows(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    report(parser.parse_args().directory)
