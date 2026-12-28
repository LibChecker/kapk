"""Stage read-only LibChecker comparison inputs in the ignored build directory."""
import base64
import os
from pathlib import Path
import subprocess
import sys
import zipfile

lc = Path(sys.argv[1]).resolve()
ref = sys.argv[2] if len(sys.argv) > 2 else "HEAD"
commit = subprocess.check_output(["git", "-C", lc, "rev-parse", "--verify", ref + "^{commit}"], text=True).strip()


def read(path):
    return subprocess.check_output(["git", "-C", lc, "show", f"{commit}:app/src/{path}"])


root = Path("build/compare") / commit
sources = root / "kotlin"
sources.mkdir(parents=True, exist_ok=True)
for name in [
    "compat/IZipFile", "compat/ZipFileCompat", "compat/ApacheZipFileDelegate",
    "utils/BoundedCopy", "domain/app/detail/model/StaticLibItem",
    "utils/manifest/BinaryXmlBounds", "utils/manifest/XmlInput",
    "utils/manifest/ManifestReader", "utils/manifest/FullManifestReader",
    "utils/apk/locale/ResourceTableInput", "utils/apk/locale/LocaleConfigIndex",
    "utils/apk/locale/LocaleResourceTable", "utils/apk/ZipDirectory",
    "utils/apk/ApkSignatureSchemeDetector",
]:
    (sources / (Path(name).name + ".kt")).write_bytes(read("main/kotlin/com/absinthe/libchecker/" + name + ".kt"))

cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
default = next(cache.glob("com.github.zhaobozhen.libraries/axml/1.1.8/*/axml-1.1.8.aar"), None)
aar = os.environ.get("AXML_AAR", default)
if not aar:
    raise SystemExit("Set AXML_AAR to the axml 1.1.8 AAR used by LibChecker.")
with zipfile.ZipFile(aar) as archive:
    (root / "axml.jar").write_bytes(archive.read("classes.jar"))
with (sources / "Corpus.kt").open("w") as out:
    out.write("package io.github.libchecker.kapk\ninternal fun corpus() = mapOf(\n")
    for name in ["base", "canada", "declarations", "declaration-split", "default-language"]:
        data = read(f"test/resources/packaged-languages/{name}.zip")
        out.write(f'    "{name}" to kotlin.io.encoding.Base64.decode("{base64.b64encode(data).decode()}"),\n')
    out.write(")\n")
print(commit)
