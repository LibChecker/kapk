"""Alternate two prebuilt detail workers on the same APK and compare ordered results."""
import os
from pathlib import Path
import shlex
import subprocess
import sys

root = Path("build/elf-perf")
main = "io.github.libchecker.kapk.DetailMain"
runtime, old, new, *only = sys.argv[1:]


def command(label, apk):
    if runtime == "android":
        remote = (root / "device").read_text().strip()
        args = [f"CLASSPATH={remote}/{label}.apk", "app_process", f"-Djava.io.tmpdir={remote}",
                "/system/bin", main, os.environ["DETAIL_DEVICE_INPUTS"].rstrip("/") + "/" + apk.name]
        return ["adb", "-s", os.environ["ANDROID_SERIAL"], "shell", shlex.join(args)]
    assert runtime == "jvm"
    cp = os.pathsep.join([str(root / label / "main"), str(root / label / "test"),
                          "build/market-benchmark/elf-reference/reader.jar", os.environ["DETAIL_CP"]])
    return [os.environ.get("DETAIL_JAVA", "java"), "-Xmx1g", "-cp", cp, main, str(apk)]


def read(worker, kind):
    row = worker.stdout.readline().split()
    if not row or row[0] != kind:
        raise RuntimeError((kind, row, worker.poll()))
    return row[1:]


for apk in sorted(Path("build/market-benchmark/inputs").glob("*.apk")):
    if only and apk.name not in only:
        continue
    workers = {}
    try:
        for label in (old, new):
            workers[label] = subprocess.Popen(command(label, apk), stdin=subprocess.PIPE,
                                               stdout=subprocess.PIPE, text=True)
            read(workers[label], "READY")
        for n in range(-4, 11):
            pair = {}
            for label in ([old, new] if n % 2 == 0 else [new, old]):
                worker = workers[label]
                print(n, file=worker.stdin, flush=True)
                if n == -4:
                    pair[label] = read(worker, "RESULT")
                    print("RESULT", runtime, apk.name, label, *pair[label], flush=True)
                row = read(worker, "TIME")
                assert int(row[0]) == n
                if runtime == "jvm":
                    rss = subprocess.check_output(["ps", "-o", "rss=", "-p", str(worker.pid)], text=True)
                    row[-1] = rss.strip()
                print("TIME", runtime, apk.name, label, *row, flush=True)
            if n == -4 and pair[old] != pair[new]:
                raise ValueError(pair)
    finally:
        for worker in workers.values():
            worker.stdin.close()
            worker.wait(timeout=30)
    assert all(worker.returncode == 0 for worker in workers.values())
