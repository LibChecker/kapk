"""Inspect the exact KMP repository staged by publishToMavenLocal before upload."""
import io
import json
from pathlib import Path
import sys
from zipfile import ZipFile

repository = Path(sys.argv[1]) / "io/github/libchecker"
version = sys.argv[2]
native = {"iosarm64", "iossimulatorarm64", "macosarm64", "linuxarm64", "linuxx64", "mingwx64"}
targets = native | {"android", "jvm", "js", "wasm-js"}
abis = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
desktop = {"linux-amd64", "linux-aarch64", "macos-amd64", "macos-aarch64", "windows-amd64"}


def artifact(module, suffix):
    f = repository / module / version / f"{module}-{version}{suffix}"
    if not f.is_file() or not f.stat().st_size:
        raise SystemExit(f"Missing artifact: {f}")
    return f


def require(ok, message):
    if not ok:
        raise SystemExit(message)


for root in ["kapk", "kapk-libdeflate"]:
    accelerated = root == "kapk-libdeflate"
    for target in sorted(targets | {""}):
        module = root + ("-" + target if target else "")
        pom = artifact(module, ".pom").read_text()
        metadata = json.loads(artifact(module, ".module").read_text())
        require(metadata["component"]["version"] == version, module)
        if accelerated:
            core = module.replace("kapk-libdeflate", "kapk")
            require(f"<artifactId>{core}</artifactId>" in pom, f"Missing core dependency in {module}")
        else:
            require("kapk-libdeflate" not in pom, f"Core depends on add-on: {module}")
        if not target:
            destinations = {v["available-at"]["module"] for v in metadata["variants"] if "available-at" in v}
            require(destinations == {root + "-" + t for t in targets}, f"Wrong targets: {destinations}")
        if target == "android":
            with ZipFile(artifact(module, ".aar")) as aar:
                libs = {p for p in aar.namelist() if p.endswith(".so")}
                expected = {f"jni/{abi}/libkapk_deflate.so" for abi in abis} if accelerated else set()
                require(libs == expected, f"Wrong JNI files in {module}: {libs}")
                if accelerated:
                    rules = aar.read("proguard.txt")
                    require(b"ProviderV1" in rules and b"NativeBridge" in rules, "Missing consumer rules")
                    with ZipFile(io.BytesIO(aar.read("classes.jar"))) as classes:
                        require("META-INF/LICENSE-libdeflate" in classes.namelist(), "Missing AAR license")
        elif target in ("", "jvm"):
            with ZipFile(artifact(module, ".jar")) as jar:
                libs = {p.split("/")[-2] for p in jar.namelist() if p.endswith((".so", ".dylib", ".dll"))}
                expected = desktop if accelerated and target else set()
                require(libs == expected, f"Wrong binaries in {module}: {libs}")
                if accelerated and target:
                    require("META-INF/LICENSE-libdeflate" in jar.namelist(), "Missing JAR license")
        else:
            artifact(module, ".klib")
            if accelerated and target in native:
                with ZipFile(artifact(module, "-cinterop-decoder.klib")) as binding:
                    files = [p for p in binding.namelist() if p.endswith("/libkapk_deflate.a")]
                    require(len(files) == 1 and b"Copyright 2016 Eric Biggers" in binding.read(files[0]),
                            f"Missing bundled library or notice in {module}")
        print("Verified", module, version)
