"""Validate both paired.py logs and write the per-build detail summary to stdout."""
from collections import defaultdict
import csv
from pathlib import Path
from statistics import median
import sys

writer = csv.writer(sys.stdout, lineterminator="\n")
writer.writerow(("runtime", "apk", "build", "entries", "pairs", "p50_ns", "p95_ns", "cpu_median_ns",
                 "allocated_median_bytes", "charged_input", "inflated", "max_rss_kib", "result_sha256"))
digests = {}
budgets = {}
for runtime, path in zip(("jvm", "android"), sys.argv[1:], strict=True):
    samples = defaultdict(dict)
    checked = set()
    for line in Path(path).read_text().splitlines():
        kind, platform, apk, label, *fields = line.split()
        assert runtime == platform
        if kind == "RESULT":
            assert digests.setdefault(apk, fields) == fields
            checked.add((apk, label))
        else:
            assert kind == "TIME"
            n, *values = map(int, fields)
            assert n not in samples[apk, label]
            samples[apk, label][n] = values
    assert len(checked) == 8 and set(samples) == checked
    for (apk, label), rows in sorted(samples.items()):
        assert set(rows) == set(range(-4, 11))
        times, cpu, allocations, charged, inflated, rss = zip(*(rows[n] for n in range(11)))
        assert len(set(charged)) == len(set(inflated)) == 1
        budget = (charged[0], inflated[0])
        assert budgets.setdefault(apk, budget) == budget
        count, digest = digests[apk]
        writer.writerow((runtime, apk, label, count, len(times), median(times), max(times), median(cpu),
                         median(allocations), charged[0], inflated[0], max(rss), digest))
assert len(digests) == 4
