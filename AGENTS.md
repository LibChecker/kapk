# Working on kapk

Read [README.md](README.md) for the public API and supported targets. Keep both documents in
English. Describe features as available only after they work on the stated
targets.

## Build and test

- Run `./gradlew assemble` to check artifacts and shared Kotlin metadata.
  A target build can pass while an intermediate source set still fails.
- Use a leading colon for core-only tasks, such as `./gradlew :jvmTest`.
  Unqualified tasks also build `kapk-libdeflate`. See the README for NDK,
  Python and Zig requirements. Keep native binaries out of the core.
- Run `./gradlew jvmTest macosArm64Test jsBrowserTest wasmJsBrowserTest testAndroidHostTest`
  for host tests and headless Chrome. Run `ANDROID_SERIAL="$serial" ./gradlew connectedAndroidDeviceTest`
  with the selected device serial for Android instrumentation.
- If Kotlin 2.5 reports that FqNames cannot be derived from
  `DirtyData.dirtyLookupSymbols` after an API change, rerun just the failed
  compilation tasks once with `-Pkotlin.incremental=false --no-build-cache`.
  Then repeat the full checks with normal settings.
- Keep shared fixtures in `commonTest`. The `local` source sets cover Android,
  JVM, and Kotlin/Native. The `java` subgroup covers Android and JVM. Keep
  iOS, macOS, Linux and Windows file adapters in `nativeMain`. The `web` source sets
  cover browser JS and Wasm. Keep npm exports in `jsMain`.
- When updating Okio, rerun the truncated and empty stream cases. The JVM
  inflater can probe for EOF after a valid stream. Okio Native can treat
  premature input exhaustion as a successful read.

## Architecture

- Keep format readers in internal packages in `kapk`. The optional
  `kapk-libdeflate` module depends on the core and is released at the same
  version. Keep its JNI, C interop, native libraries and R8 rules there.
- Keep binary parsing, queries, models, limits, and errors in `commonMain`.
  Confine platform file access, decompression, and JS interop to adapters.
  Keep Android framework types and LibChecker dependencies out of the public API.
- LibChecker owns package selection, PackageManager calls, import staging,
  cache revisions, Rules, Room, and UI. Keep kapk usable on a standalone APK.
  Work on the consumer in a separate task.
- Use Okio for file access and buffering where available. Keep ZIP entry
  identity, directory order, duplicate names, and offsets under kapk's control.
- Implement Android binary XML (AXML) in common Kotlin. The manifest reader
  consumes XML events and interprets namespaces and typed attributes.
  Share string pool and typed value decoding with the resource table (ARSC)
  reader. Preserve unresolved references. Keep the Java AXML reader in
  comparison tests outside the common implementation.
- Check file-level licenses before porting code or fixtures. Preserve
  applicable copyright notices, attribution, and modification notices.

## Implementation order

1. Prove range reads and raw DEFLATE on Android, desktop JVM, `macosArm64`,
   browser `js`, and browser `wasmJs` with the same fixture. Test
   `Blob.slice()` and `DecompressionStream("deflate-raw")` in both web targets.
   Report an unsupported backend explicitly when the browser lacks it.
2. Build bounded binary readers and ZIP32/ZIP64 directory traversal. Support
   selective scans for one-off queries and a reusable index for repeated reads.
3. Add AXML events, then manifest queries. Decode only requested fields.
   Add resource configuration enumeration and targeted string resolution.
4. Compare results with LibChecker before migrating any reader. Extend
   coverage to split APKs, signing structures, and native library offsets.

## I/O and ownership

- Use one `ReadSession` per open archive and derive child ranges with
  `session.root.slice(offset, length)`. All slices share the page cache and
  `ReadBudget`. Close the session after its readers finish. The caller
  retains ownership of the underlying `ArchiveSource`.
- Keep `BinaryReader` windows short-lived. A single-page window references
  the page even after eviction. A cross-page window copies its requested
  bytes. The cache limit excludes windows retained by the caller.
- Charge page misses including prefetch. Reserve the compressed range before
  decoding and charge output chunks before delivery. Failed and cancelled
  reads keep their charges. Consumers may receive a prefix before failure.
- Use suspending reads at explicit offsets. Decode buffered primitives
  synchronously. Use checked 64-bit ranges and reject offsets that lose
  precision at the JavaScript boundary.
- Keep each query's cursor and inflater private. Share only a complete
  index. Coordinate concurrent index construction and serialize access to
  sources that cannot handle concurrent reads.
- Only try whole-entry acceleration before reading compressed input.
  Include the full reused arrays and possible JNI copies in the workspace
  check. Settle output reservations even on cancellation. Keep the platform
  path for prefixes, streams, nested inputs and active JVM read-ahead.
- Close sources opened by kapk. Leave borrowed sources open. Release entry
  readers and inflaters on success, failure, and cancellation. Reject reads
  after the archive closes.
- Read stored entries through bounded slices. Inflate compressed entries
  sequentially. Require an explicit budget and storage policy before
  buffering or staging an entire nested archive.
- Limit input bytes, actual decompressed output, retained memory, entry
  counts, and nesting separately. Charge nested reads to the parent budget.
  Check cancellation during I/O, inflation, and long parsing loops. Propagate
  cancellation to the caller.

## Result semantics

- Track completeness per query. Distinguish unrequested fields, confirmed
  absence, partial evidence, and failure. If a directory scan stops early,
  keep libraries already found and mark the list incomplete.
- Validate lengths and offsets against the enclosing region before reading
  or allocating. Report ambiguous critical entries, malformed data,
  unsupported formats, I/O failures, and exhausted budgets separately.
  A prefix read cannot establish a full entry's CRC.
- Keep split provenance. Check package identity, version, and split
  dependencies before combining members. An APKS archive may contain
  mutually exclusive variants. Respect declared membership in XAPK files.
- Report signing scheme indicators separately from signature verification.
  Derive stored library data offsets from the local ZIP header. Report
  16 KiB ZIP alignment separately from ELF load segment alignment.

## Verification

- Keep Android and desktop JVM bytecode at Java 17. Check both target
  compilation and the consumer R8 run in [benchmarks](benchmarks/README.md).
  Keep optional LibChecker sources confined to the comparison test build.
- For decoder changes, run `kapk-libdeflate/native/check.sh` and
  `ANDROID_SERIAL="$serial" samples/accelerator/check.sh`. Verify the plain,
  accelerated and missing-ABI flavors. Run `sdk/checks/linux.sh --libdeflate`
  after linking both Linux add-on tests. Keep the independent Native
  registration test free of references to the add-on.
- Before tagging, stage both modules with `publishToMavenLocal` in an
  isolated Maven repository. Check `sdk/checks/maven.py` and
  `sdk/checks/consumer.sh` as in [.github/workflows/publish.yml](.github/workflows/publish.yml).
  The macOS build includes all JVM binaries and Apple static libraries.

- Run shared fixtures on all five initial targets. Compare normalized values
  and completeness. Record the browser and target for web runs. A Node.js
  run alone cannot validate browser file access.
- Check public API changes through the separate build in `samples/consumer`.
  Run `./gradlew -p samples/consumer jvmTest compileAndroidMain compileKotlinMacosArm64 compileKotlinJs compileKotlinWasmJs`.
  Add the Linux and iOS compilation tasks when validating those targets.
  Keep consumer examples independent of internal classes and friend paths.
- Cover ZIP64 extra fields, misleading end signatures in comments, data
  descriptors, duplicate names, truncated chunks, invalid string indices,
  budget exhaustion, cancellation, and handle ownership.
- Cross-check supported cases with LibChecker and independent tools such
  as `aapt2` and `zipalign`. Investigate discrepancies before accepting a
  new expected result.
- For performance changes, compare identical inputs on the same device and
  build configuration. Separate cold opens from repeated queries. Report
  median and p95 latency, bytes read and inflated, directory scans, peak
  memory, and release size changes against a named baseline.
- Report commands, results, and skipped targets with reasons. Keep temporary
  measurements and machine-specific paths out of project documentation.

## Manifest compatibility

- Keep declaration attributes in XML order and scoped to their original
  elements. Consumers can choose their own precedence. A flattened overlay
  map may discard attributes, so compare individual fields with AAPT2.
- Preserve optional malformed string keys in partial results. Keep package
  identity checks strict. Never substitute a raw string for an invalid typed
  string, or an inferred boolean for an unresolved reference.
- Keep the zero-size `TYPE_INT_HEX` exception local to fixed 20-byte XML
  attributes with a zero reserved byte. The enclosing record supplies the
  exact eight-byte value boundary. ARSC and XML text still require valid
  value lengths.

## ZIP queries

- Use `ZipArchive.select` for a single scan. Use `index()` for repeated
  lookups. Keep directory order and raw names. A duplicate name makes
  `find` ambiguous even when one entry looks valid.
- Keep overview candidates local to the query. Validate every record
  and account for Unicode aliases before discarding unrelated names.
  Never use a filtered list as the archive's complete index.
- Browser header batches are private to one ordered traversal. Limit a
  batch to 64 ranges and 256 KiB, subject to the caller's buffer limit.
  Keep the sequential fallback for tight budgets. Check names, ZIP64
  fields and descriptors even when the local headers arrive together.
- The local header determines the data offset. `storedSource` grants
  bounded random access without a CRC guarantee. Only a successful full
  `readTo` or `readBytes` checks the entry size and CRC.

## Android binary fixtures

Run `./fixtures/generate.sh` after editing the fixture resources or manifest.
It links the base and split APKs with AAPT2 and generates `Fixtures.kt` for
all test targets. Check the reference dumps under `build/fixtures` and review
any offsets used by malformed-input tests before accepting changes.

Run `./fixtures/binaries.sh` with Android NDK r27 and the SDK to rebuild
the small DEX and ARM shared objects. Compare the `dexdump` and
`llvm-readelf` reports in `build/fixtures`. A compiler change may alter
the build IDs or the byte offsets used by corruption tests.

For the optional bundletool check, run both fixture scripts above, then
`./fixtures/bundle.sh` with bundletool 1.18.3 on PATH or set `BUNDLETOOL`
to its executable. Run `./gradlew jvmTest -Pkapk.bundleCheck --tests "*BundleComparison"`.
The test compares selected paths and manifest identities with
`bundletool extract-apks`, then queries resources, DEX and ELF across
the selected set. Keep generated signed archives under the build directory.

Bundletool can omit `versionCodeMajor` on configuration APKs. Limit this
exception to named configuration members of a declared TOC. Explicit
split sets and XAPK members require equal version codes.

## DEX fixtures

Run `./fixtures/dex.sh` after a JVM build to regenerate the annotated DEX
with the Gradle-cached Kotlin compiler and D8. Check
`build/fixtures/dex/annotations.txt` against the assertions. The fixture
includes real Kotlin metadata, Java annotations, and strings that have no
method-body references. Keep version inference and marker interpretation
in the consumer.

Use the SDK disassembly for independent string and method operand checks.
A method ID or string ID alone never establishes use by a class. Keep IDs
local to one logical DEX. Validate widths before advancing, skip payload
contents, and retain partial results across recoverable operand errors.
Benchmark typed and ID visitors on the same frozen input before comparing
timings. See [DEX measurements](benchmarks/README.md#dex-measurements).

## DEX scan boundaries

- Share the DEX view across projections, but never share a numeric ID
  across logical files. Close each borrowed view on return, failure and
  cancellation. Compressed code queries need bounded random access.
- A traversal can reuse its private output array after the previous
  borrowed view closes. Clip each reader to its entry's declared size.
  Standalone views and public streaming callbacks must never receive a
  buffer that a later read can overwrite.
- Direct inflation still reserves compressed input and charges output
  before accepting it. Check cancellation between blocks and verify
  size and CRC on completion. Keep prefix reads separate.
- Keep desktop JVM read-ahead opt-in. Only overlap mandatory reads from
  sources that support concurrency. Bound both buffers together, keep
  result processing ordered and join outstanding work on cancellation.
  Fall back to serial traversal for short-circuit queries and tight budgets.
- Only publish a complete caller index. Its budget is independent of the
  APK input and inflation limits. A single reader can hold up to four
  immutable, entry-clipped page windows for interleaved DEX tables.
- Keep the descriptor stream forward-only. Do not infer class definitions
  from type IDs. A scan stopped by request cannot certify the remaining CRC.
- Keep in-memory DEX projections equivalent to the paged reader. Check
  the entire MUTF-8 string even after a prefix mismatch. Charge skipped
  annotation subtrees for their records and enforce depth and width limits.
  A validated string slot can defer allocating the Kotlin string.
- Check the actual instrumentation test count. A runner installation
  failure can leave Gradle reporting success with zero tests. If the
  device appears twice, select the USB transport explicitly.

## Platform checks

- Cross-link Windows x64 tests with `./gradlew linkDebugTestMingwX64`.
  Run `gradlew.bat mingwX64Test` on Windows and check the executed test count.
  Keep zlib calls portable across 32-bit and 64-bit C `unsigned long` types.
- Cross-link Linux tests with `./gradlew linkDebugTestLinuxArm64 linkDebugTestLinuxX64`.
  Run `./sdk/checks/linux.sh` on a Docker host supporting both architectures.
  A skipped Linux test task on macOS does not count as execution.
- Build iOS with `./gradlew assembleKapkReleaseXCFramework linkDebugTestIosArm64`.
  Run `./gradlew iosSimulatorArm64Test --device "<udid>"` and
  `./sdk/apple/compile.sh` on macOS. The latter links a Swift consumer
  against both slices. Run its simulator binary against a generated base APK.
- Run `./gradlew packJsSdk` and `./sdk/checks/install.sh` after generating
  fixtures. Pass `build/fixtures/test.apks` to the install script for
  additional bundletool coverage. The script installs the local tarball
  offline and checks a strict TypeScript consumer plus the JS runtime.
- For a browser smoke test, serve `sdk/checks/browser.html` beside the
  generated `build/sdk/kapk.mjs` on localhost. Choose a generated fixture.
  The page should display the package and French label without transmitting
  the file. Keep test APKs outside the served directory.
