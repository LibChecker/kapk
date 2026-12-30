"""Report paired entry-query runs. Usage: python3 entry_report.py LOG_DIRECTORY"""
import csv
import math
from pathlib import Path
import statistics
import sys

root = Path(sys.argv[1])
apks = {"60d653e1ab01": "WeChat", "555d184cef8a": "QQ", "c7e386a42704": "Douyin", "3f2950c7efbb": "Bilibili"}
queries = {
    "paths": ("assets", "suffix", "combined", "prefix12"),
    "libraries": ("libraries", "offsets"),
    "layout": ("layout",),
    "reused": ("indexedSuffix", "indexedLayout"),
}
inputs = (Path(__file__).parent / "README.md").read_text()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def logs(path):
    for line in path.read_text().splitlines():
        parts = line.strip().split()
        if parts and parts[0] in {"ENTRY", "ENTRY_IO", "MARKET", "RSS", "VERIFIED", "FULL"}:
            yield parts


def summary(observations):
    durations, allocations, charged, inflated = zip(*observations)
    p50 = statistics.median(durations)
    p95 = sorted(durations)[math.ceil(len(durations) * .95) - 1]
    return [p50, p95, statistics.median(allocations), statistics.median(charged), statistics.median(inflated)]


rss = {}
for path in root.glob("rss-*.log"):
    for data in logs(path):
        if data[0] == "RSS":
            _, apk, mode, size = data
            rss[apk, mode] = int(size)

writer = csv.writer(sys.stdout, lineterminator="\n")
fields = ("p50_ns", "p95_ns", "median_allocated_bytes", "charged_bytes", "inflated_bytes",
          "read_bytes", "directory_midpoint_reads", "peak_rss_kib")
writer.writerow(["runtime", "apk", "sha256_prefix", "query", "pairs", "p50_reduction_pct"] +
                [v + "_" + f for v in ("baseline", "candidate") for f in fields])
verified = {}
for runtime in ("android", "jvm"):
    io = {}
    for parts in logs(root / f"{runtime}-entryIo.log"):
        if parts[0] == "ENTRY_IO":
            _, apk, case, fast, read, scans = parts
            io[apk, case, fast] = [int(read), int(scans)]
    for mode, cases in queries.items():
        samples = {}
        checked = set()
        known = set()
        for parts in logs(root / f"{runtime}-{mode}.log"):
            if parts[:2] == ["MARKET", "input"]:
                digest = parts[-1].split("=")[-1]
                require(len(digest) == 64 and digest.startswith(parts[2]) and digest in inputs, digest)
                known.add(parts[2])
            if parts[0] == "VERIFIED":
                checked.add(parts[1])
            if parts[0] in ("VERIFIED", "FULL"):
                key = (mode, parts[0], parts[1])
                require(verified.setdefault(key, parts[2:]) == parts[2:], f"Different results for {key}")
            if parts[0] == "ENTRY" and int(parts[3]) >= 0:
                _, apk, case, index, fast, *values = parts
                rows = samples.setdefault((apk, case, fast), [])
                require(int(index) == len(rows), parts)
                rows.append(list(map(int, values)))
        require(known == checked == set(apks), f"Incomplete run for {runtime} {mode}")
        for case in cases:
            count = 11 if case in ("layout", "indexedLayout") else 31 if case == "indexedSuffix" else 15
            for apk, name in apks.items():
                values = []
                for fast in ("false", "true"):
                    key = (apk, case, fast)
                    require(len(samples[key]) == count, key)
                    peak = ""
                    if runtime == "android" and case == "layout":
                        peak = rss[apk, "layoutOnly" if fast == "true" else "layoutFull"]
                    values.append(summary(samples[key]) + io[key] + [peak])
                reduction = round(100 * (1 - values[1][0] / values[0][0]), 1)
                writer.writerow([runtime, name, apk, case, count, reduction, *values[0], *values[1]])
