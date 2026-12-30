"""Summarize one JVM and one Android migration log, in that order."""
from collections import defaultdict
import csv
from pathlib import Path
from statistics import median
import sys

writer = csv.writer(sys.stdout, lineterminator="\n")
writer.writerow(("runtime", "apk", "query", "path", "pairs", "p50_ns", "p95_ns", "cpu_median_ns",
                 "allocated_median_bytes", "archive_read_bytes", "archive_inflated_bytes", "staged_bytes"))
for runtime, path in zip(("jvm", "android"), sys.argv[1:], strict=True):
    samples = defaultdict(list)
    io = {}
    staged = {}
    done = set()
    for line in Path(path).read_text().splitlines():
        match line.split():
            case ["MIGRATION_DONE", apk]:
                done.add(apk)
                continue
            case ["XML_TIME", apk, mode, n, elapsed, cpu, allocation]:
                key = apk, "xml", ("visit", "plain", "tokens")[int(mode)]
            case ["ELF_COUNT", apk, "detail", _, _, _, size]:
                staged[apk] = int(size)
                continue
            case ["ELF_TIME", apk, mode, candidate, n, elapsed, cpu, allocation, read, inflated]:
                key = apk, mode, "kapk" if candidate == "true" else "reference"
                if n == "-4":
                    io[key] = (int(read), int(inflated))
            case _:
                continue
        if int(n) >= 0:
            samples[key].append((int(elapsed), int(cpu), int(allocation)))
    assert len(done) == 4 and len(samples) == 28
    for key, rows in sorted(samples.items()):
        assert len(rows) == 11
        times, cpu_times, allocations = zip(*rows)
        extra = staged[key[0]] if key[1:] == ("detail", "kapk") else ""
        writer.writerow((runtime, *key, len(rows), median(times), max(times), median(cpu_times),
                         median(allocations), *io.get(key, ("", "")), extra))
