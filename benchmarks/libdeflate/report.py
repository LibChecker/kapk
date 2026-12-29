"""Summarize the paired Pixel, desktop JVM and Native runs. Reject incomplete measurements."""
import csv
import math
from pathlib import Path
import re
import statistics
import sys

names = ["QQ", "Bilibili", "WeChat", "Douyin"]
expected = [43, 39, 18, 54]
inputs = [
    "555d184cef8a9028b871972ec8d05352e2af9c9105bac3d1d8d948330b9b63ac",
    "3f2950c7efbbc58c85f32785baabdff41945b3ff5b300944e104795ca54acd8c",
    "60d653e1ab015a9f7a186771fcde6f9dfaccb20ef0de7f38bc7a917d157d83db",
    "c7e386a42704b46189a7e4a583f9ac9c4dce877350bca669c63e15def116b596",
]
pixel, jvm, native = map(Path, sys.argv[1:4])
if [line.split()[0] for line in (pixel / "inputs.sha256").read_text().splitlines()] != inputs:
    raise ValueError("Wrong APK hashes or file order")


def result(name):
    text = (pixel / (name + ".log")).read_text()
    if "DONE" not in text:
        raise ValueError("Incomplete: " + name)
    return text


def memory(i, query, flag):
    text = result(f"{i}-{query}-{flag}")
    high, pss = re.search(r"MEMORY (\d+) (\d+)", text).groups()
    return [round(int(value) / 1024, 2) for value in (high, pss)]


def median(rows, column, divisor):
    return round(statistics.median(int(row[column]) / divisor for row in rows), 2)


def timings(runtime, i, query, repeat=False):
    suffix = []
    label = query + ("-repeat" if repeat else "")
    if runtime == "android":
        text = result(f"{i}-{label}")
        matches = re.findall(r"TIME " + query + r" (-?\d+) (true|false) (\d+) (\d+) (\d+) (\d+)", text)
        suffix = re.findall(r"Thermal Status: (\d+)", text)
        if len(suffix) != 2:
            raise ValueError("Missing thermal state")
    else:
        text = (jvm if runtime == "jvm" else native).read_text()
        prefix = "JVM" if runtime == "jvm" else "NATIVE"
        matches = re.findall(f"{prefix} {i} {query} " + r"(-?\d+) (true|false) (\d+) (\d+)", text)
        if f"VERIFIED {i} {expected[i]}" not in text:
            raise ValueError("Missing byte comparison")
    rows = [[m for m in matches if int(m[0]) >= 0 and m[1] == flag] for flag in ("false", "true")]
    n = len(rows[0])
    pairs = (21 if repeat else 15) if runtime == "android" else 9
    if n != pairs or any([int(m[0]) for m in r] != list(range(n)) for r in rows):
        raise ValueError(f"Incomplete pairs: {runtime}, {i}, {query}")
    counts = [{int(m[-1]) for m in r} for r in rows]
    if counts[0] != {0} or len(counts[1]) != 1 or not 0 < min(counts[1]) <= expected[i]:
        raise ValueError("Unexpected decoder counts")
    ms = [[int(m[2]) / 1e6 for m in r] for r in rows]
    before, after = map(statistics.median, ms)
    paired = [100 * (1 - b / a) for a, b in zip(*ms)]
    p95 = [round(sorted(values)[math.ceil(0.95 * n) - 1], 2) for values in ms]
    if runtime == "android":
        suffix += [median(r, 3, 1) for r in rows] + [median(r, 4, 2**20) for r in rows]
        suffix += [""] * 4 if repeat else memory(i, query, "false") + memory(i, query, "true")
    else:
        suffix = [""] * 10
    return [runtime, names[i], inputs[i][:12], label, expected[i], min(counts[1]), n,
            round(before, 2), round(after, 2), round(100 * (1 - after / before), 1), *p95,
            round(statistics.median(paired), 1), sum(x >= 30 for x in paired), *suffix]


cancellations = []
for i in range(4):
    samples = re.findall(r"^CANCEL (\d+) (\d+)$", result(f"{i}-cancel"), re.M)
    if [int(idx) for idx, _ in samples] != list(range(1, 26)):
        raise ValueError("Incomplete native cancellation samples")
    cancellations.extend(int(ns) / 1e6 for _, ns in samples)
print(f"100 cancellations in ms: median {statistics.median(cancellations):.3f}, "
      f"P95 {sorted(cancellations)[94]:.3f}, max {max(cancellations):.3f}", file=sys.stderr)

writer = csv.writer(sys.stdout, lineterminator="\n")
writer.writerow(("target,apk,sha256_prefix,query,dex_files,accelerated_files,pairs,system_p50_ms,addon_p50_ms,"
                 "reduction_pct,system_p95_ms,addon_p95_ms,paired_reduction_pct,pairs_at_least_30pct,"
                 "thermal_start,thermal_end,system_cpu_ms,addon_cpu_ms,system_alloc_mib,addon_alloc_mib,"
                 "system_rss_mib,system_post_pss_mib,addon_rss_mib,addon_post_pss_mib").split(","))
for i in range(4):
    if f"VERIFIED {expected[i]} " not in result(f"{i}-verify"):
        raise ValueError("Missing DEX byte comparison")
for runtime in ("android", "jvm", "macosArm64"):
    for query in ("markers", "mixed"):
        for i in (2, 0, 3, 1):
            writer.writerow(timings(runtime, i, query))
writer.writerow(timings("android", 1, "mixed", repeat=True))
