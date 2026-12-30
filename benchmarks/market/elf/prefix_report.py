"""Summarize alternating PrefixTest and MigrationMain prefix scans."""
import csv
from collections import defaultdict
from pathlib import Path
from statistics import median
import sys

with Path(__file__).with_name("prefix.csv").open("w", newline="") as output:
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow("runtime apk reuse mode rounds p50_ns p95_ns cpu_median_ns allocation_median_bytes read_bytes inflated_bytes midpoint_reads".split())
    for platform, log in zip(("jvm", "android"), sys.argv[1:], strict=True):
        groups = defaultdict(list)
        for line in Path(log).read_text().splitlines():
            if line.strip().startswith("PREFIX "):
                _, apk, reuse, mode, index, *values = line.split()
                groups[apk, reuse, mode].append([int(index), *map(int, values)])
        assert len(groups) == 40
        for key, rows in sorted(groups.items()):
            rounds, ns, cpu, allocated, reads, inflated, midpoint = zip(*rows)
            assert list(rounds) == list(range(12))
            assert len(set(inflated)) == 1
            writer.writerow([platform, *key, len(rows), int(median(ns)), max(ns), int(median(cpu)),
                             int(median(allocated)), int(median(reads)), inflated[0], int(median(midpoint))])
