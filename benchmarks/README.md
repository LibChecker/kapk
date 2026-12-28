# Compare readers on Android

Use a separate verification checkout of kapk with a JDK 17 toolchain, a
connected Android device and a local LibChecker checkout. The comparison
uses the original LibChecker readers at a specified Git commit. It stages
only the required files under the ignored build directory. Local edits in
the LibChecker checkout do not affect the comparison.

Run the following from the kapk root. Set `LC_ROOT` to the checkout,
`LC_REF` to a commit, and `serial` to the selected device. The preparation
script looks in the Gradle cache for the axml 1.1.8 AAR. Set `AXML_AAR`
to supply it directly.

```sh
ref=$(python3 benchmarks/prepare.py "$LC_ROOT" "$LC_REF")
ANDROID_SERIAL="$serial" ./gradlew connectedAndroidDeviceTest \
  -Pkapk.compare="$ref" \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.libchecker.kapk.ReaderComparison
grep KapkCompare build/outputs/androidTest-results/connected/*/*/*ReaderComparison*.txt
```

The test compares manifest declarations, static library dependencies,
permission SDK limits, component flags and icons, ZIP entry order, signing scheme
indicators, and resource locales. It measures identity queries on the
instrumentation APK and an archive with 4,097 entries. Each round alternates
the order of the two readers. After 15 warmups it records 61 observations
per reader. Open timings include file open and close with a warm OS cache.
Reuse timings include the existing ZIP handle on the reference side and
the completed identity cache on the kapk side.

ART allocation counters and sampled heap sizes cover the process. The
high-water mark includes both readers and the test runner. Use the same
device and inputs for comparisons. The test uses debug instrumentation.
Production R8 timings may differ.

## Estimate the Android code size

```sh
./gradlew assembleAndroidMain
python3 benchmarks/r8_size.py
```

The script runs the Android Gradle plugin's R8 in release mode on two small
consumers with the same Kotlin, Okio, and coroutine dependencies. The second
opens a local APK and queries its basic manifest. Compare raw DEX and zlib
level 9 sizes. These deltas estimate the cost for this call graph. Measure
the consuming app separately before removing its existing dependencies.
