"""Measure an Android consumer with and without the kapk manifest path."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile
import zlib

parser = argparse.ArgumentParser()
parser.add_argument("--min-api", type=int, default=24, help="minimum Android API level (default: 24)")
parser.add_argument("--dex", action="store_true", help="compare DEX call graphs as well")
parser.add_argument("--scan", action="store_true", help="measure the combined scan and opt-in index")
parser.add_argument("--overview", action="store_true", help="measure the one-shot APK overview")
parser.add_argument("--aar", default="build/outputs/aar/kapk.aar")
args = parser.parse_args()

sdk = Path(os.environ["ANDROID_HOME"])
android = sdk / "platforms/android-36/android.jar"
cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"


def jar(group, module, version):
    return next(cache.glob(f"{group}/{module}/{version}/*/{module}-{version}.jar"))


r8 = jar("com.android.tools.build", "builder", "9.5.3")
subprocess.run(["java", "-cp", r8, "com.android.tools.r8.R8", "--version"], check=True)

shared = [
    jar("org.jetbrains.kotlin", "kotlin-stdlib", "2.5.0"),
    jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.11.0"),
    jar("com.squareup.okio", "okio-jvm", "3.19.0"),
    jar("org.jetbrains.kotlinx", "kotlinx-serialization-core-jvm", "1.13.0"),
    jar("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm", "1.13.0"),
    jar("org.jetbrains", "annotations", "23.0.0"),
]
reader = """
    public static Object open(String path, kotlin.coroutines.Continuation<?> c) throws Exception {
        return io.github.libchecker.kapk.LocalApkKt.open(io.github.libchecker.kapk.Apk.INSTANCE,
            path, new io.github.libchecker.kapk.ApkOptions(), (kotlin.coroutines.Continuation)c);
    }
    public static Object query(io.github.libchecker.kapk.ApkArchive apk, kotlin.coroutines.Continuation<?> c) throws Exception {
        return apk.readManifest(io.github.libchecker.kapk.ManifestQuery.Companion.getBasic(),
            (kotlin.coroutines.Continuation)c);
    }
    public static String name(io.github.libchecker.kapk.ApkManifest manifest) {
        return manifest.getIdentity().getPackageName();
    }
    public static void close(io.github.libchecker.kapk.ApkArchive apk) { apk.close(); }
"""


overview = """
    public static Object overview(String path, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.LocalApkKt.overview(io.github.libchecker.kapk.Apk.INSTANCE,
            path, null, new io.github.libchecker.kapk.ApkOptions(), c);
    }
    public static int count(io.github.libchecker.kapk.ApkOverview result) {
        return result.getEntryCount() + result.getDexFiles().size() + result.getNativeLibraries().size();
    }
"""


dex_view = """
    public static Object view(io.github.libchecker.kapk.ApkArchive apk, String path,
            kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexViewKt.openDex(apk, path, 0L,
            new io.github.libchecker.kapk.DexLimits(), c);
    }
    public static Object annotations(io.github.libchecker.kapk.DexView view,
            kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexAnnotationsKt.annotations(view,
            new io.github.libchecker.kapk.DexAnnotationQuery(), c);
    }
    public static Object strings(io.github.libchecker.kapk.DexView view, String prefix,
            kotlin.coroutines.Continuation c) throws Exception {
        return view.stringsWithPrefix(prefix, 16384, c);
    }
    public static void release(io.github.libchecker.kapk.DexView view) { view.close(); }
"""
typed_visitor = """
    public static Object typed(io.github.libchecker.kapk.DexView view,
            kotlin.jvm.functions.Function1 callback, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexCodeKt.visitInstructions(view,
            new io.github.libchecker.kapk.DexCodeQuery(), callback, c);
    }
"""
id_visitor = """
    public static Object ids(io.github.libchecker.kapk.DexView view,
            io.github.libchecker.kapk.DexReferenceVisitor callback, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexCodeKt.visitReferenceIds(view,
            new io.github.libchecker.kapk.DexCodeQuery(), callback, c);
    }
"""


scan = """
    public static io.github.libchecker.kapk.DexScanQuery plan(String owner, String name, String value) {
        var method = new io.github.libchecker.kapk.DexMethodPattern(owner, name, null, null);
        var filters = new io.github.libchecker.kapk.DexClassFilter(null, null,
            java.util.Collections.singleton(value), java.util.Collections.singleton(method));
        return new io.github.libchecker.kapk.DexScanQuery(
            java.util.Collections.singletonMap("rule", java.util.Collections.singletonList(filters)),
            new io.github.libchecker.kapk.DexAnnotationQuery(), java.util.Collections.singleton("~~R8"),
            java.util.Collections.emptySet(), 16384);
    }
    public static Object combined(io.github.libchecker.kapk.ApkArchive apk,
            io.github.libchecker.kapk.DexScanQuery query, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexArchiveKt.scanDex(apk, query,
            io.github.libchecker.kapk.DexEntryScope.ROOT, new io.github.libchecker.kapk.DexLimits(), c);
    }
    public static Object reuse(io.github.libchecker.kapk.DexView view,
            io.github.libchecker.kapk.DexScanQuery query, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexScanKt.scan(view, query, c);
    }
"""
caller_index = """
    public static Object index(io.github.libchecker.kapk.DexView view,
            kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexCallerIndexKt.prepareCallerIndex(view, 4194304L, c);
    }
"""
stream = """
    public static Object stream(io.github.libchecker.kapk.ApkArchive apk,
            kotlin.jvm.functions.Function3 visit, kotlin.coroutines.Continuation c) throws Exception {
        return io.github.libchecker.kapk.DexClassStreamKt.visitDexClasses(apk,
            io.github.libchecker.kapk.DexEntryScope.ROOT, new io.github.libchecker.kapk.DexLimits(),
            16777216, visit, c);
    }
"""


def shrink(folder, extra):
    folder.mkdir()
    src = folder / "Consumer.java"
    src.write_text("""
@SuppressWarnings({"unchecked", "rawtypes"})
public class Consumer {
    public static okio.Buffer buffer(byte[] b) { return new okio.Buffer().write(b); }
    public static Object io() { return kotlinx.coroutines.Dispatchers.getIO(); }
""" + extra + "}\n")
    rules = folder / "rules.pro"
    rules.write_text("-keep,allowoptimization class Consumer { public static *; }\n")
    inputs = shared + ([kapk] if extra else [])
    subprocess.run(["javac", "--release", "17", "-cp", os.pathsep.join(map(str, inputs)), src], check=True)
    out = folder / "out.zip"
    subprocess.run([
        "java", "-Xmx2g", "-cp", r8, "com.android.tools.r8.R8",
        "--min-api", str(args.min_api), "--release", "--lib", android, "--pg-conf", rules, "--output", out,
        folder / "Consumer.class", *inputs,
    ], check=True)
    with zipfile.ZipFile(out) as archive:
        dex = archive.read("classes.dex")
        return len(dex), len(zlib.compress(dex, 9))


with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    kapk = root / "kapk.jar"
    with zipfile.ZipFile(args.aar) as aar:
        kapk.write_bytes(aar.read("classes.jar"))
    baseline = shrink(root / "baseline", "")
    current = shrink(root / "reader", reader)
    print("                  DEX    zlib-9 (bytes)")
    for label, sizes in [("baseline", baseline), ("reader", current),
                         ("delta", tuple(b - a for a, b in zip(baseline, current)))]:
        print(f"{label:<16} {sizes[0]:>7} {sizes[1]:>7}")

    if args.dex:
        common = reader + dex_view
        for label, code in [("dex-view", common), ("typed", common + typed_visitor), ("ids", common + id_visitor)]:
            raw, compressed = shrink(root / label, code)
            print(f"{label:<16} {raw:>7} {compressed:>7}")

    if args.scan:
        common = reader + dex_view
        for label, code in [("batch", common + scan), ("with-index", common + scan + caller_index),
                            ("class-stream", reader + stream)]:
            raw, compressed = shrink(root / label, code)
            print(f"{label:<16} {raw:>7} {compressed:>7}")

    if args.overview:
        raw, compressed = shrink(root / "overview", overview)
        print(f"{'overview':<16} {raw:>7} {compressed:>7}")
