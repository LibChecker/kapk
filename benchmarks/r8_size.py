"""Measure an Android API 26 consumer with and without the kapk manifest path."""
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile
import zlib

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
    jar("com.squareup.okio", "okio-jvm", "3.18.2"),
    jar("org.jetbrains.kotlinx", "kotlinx-serialization-core-jvm", "1.11.0"),
    jar("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm", "1.11.0"),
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
        "--min-api", "26", "--release", "--lib", android, "--pg-conf", rules, "--output", out,
        folder / "Consumer.class", *inputs,
    ], check=True)
    with zipfile.ZipFile(out) as archive:
        dex = archive.read("classes.dex")
        return len(dex), len(zlib.compress(dex, 9))


with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    kapk = root / "kapk.jar"
    with zipfile.ZipFile("build/outputs/aar/kapk.aar") as aar:
        kapk.write_bytes(aar.read("classes.jar"))
    baseline = shrink(root / "baseline", "")
    current = shrink(root / "reader", reader)
    print("                  DEX    zlib-9 (bytes)")
    for label, sizes in [("baseline", baseline), ("reader", current),
                         ("delta", tuple(b - a for a, b in zip(baseline, current)))]:
        print(f"{label:<16} {sizes[0]:>7} {sizes[1]:>7}")
