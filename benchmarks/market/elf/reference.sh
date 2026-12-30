#!/bin/sh
# Build a test-only reference from a local checkout. Nothing is published.
set -eu
src="${1:-../LibChecker}/app/src/main/kotlin/com/absinthe/libchecker/utils/elf"
out=build/market-benchmark/elf-reference
mkdir -p "$out/classes"
cat > "$out/Timber.java" <<'JAVA'
package timber.log;
public class Timber {
    public static void w(String text) {}
    public static void d(String text, Object value) {}
}
JAVA
cat > "$out/ElfTypeKt.java" <<'JAVA'
package com.absinthe.libchecker.annotation;
public class ElfTypeKt { public static final int ET_NOT_ELF = -1; }
JAVA
cat > "$out/Reference.java" <<'JAVA'
package com.absinthe.libchecker.utils.elf;
public class Reference {
    public static ElfParser open(byte[] bytes) { return new ElfParser(bytes, () -> {}); }
}
JAVA
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
stdlib=$(find "$cache/org.jetbrains.kotlin/kotlin-stdlib/2.5.0" -name 'kotlin-stdlib-2.5.0.jar' | head -1)
test -f "$stdlib"
compiler=$(python3 - "$cache" <<'PYTHON'
from pathlib import Path
import os, sys
cache = Path(sys.argv[1])
def jar(group, name, version):
    return str(next((cache / group / name / version).glob(f"*/{name}-{version}.jar")))
jars = [jar("org.jetbrains.kotlin", name, "2.5.0") for name in [
    "kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-build-tools-api", "kotlin-daemon-embeddable"
]]
jars += [jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
         jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
         jar("org.jetbrains", "annotations", "23.0.0")]
print(os.pathsep.join(jars))
PYTHON
)
java -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 17 \
    -no-reflect -no-stdlib -cp "$stdlib" -d "$out/classes" "$src/source/ElfStreamFiles.kt"
javac --release 17 -cp "$out/classes:$stdlib" -d "$out/classes" "$out"/*.java \
    "$src/Elf.java" "$src/ElfParser.java" "$src"/source/*.java
jar cf "$out/reader.jar" -C "$out/classes" .
