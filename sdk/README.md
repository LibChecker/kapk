# kapk for JavaScript

Install the local npm archive or copy `kapk.mjs` into a browser project.
The ES module includes its runtime. No server or Android installation is
required to read a file.

```js
import { open } from "@libchecker/kapk";

async function inspect(file) {
  const apk = await open(file);
  try {
    const info = await apk.readManifest(true);
    const label = info.labelId == null
      ? info.label
      : await apk.resolveString(info.labelId, "fr");
    return { name: info.packageName, version: info.versionCode, label };
  } finally {
    apk.close();
  }
}
```

Use `open(file)` for a File or Blob and `openBytes(array)` for a Uint8Array.
Pass `true` to `readManifest` for permissions and components. Version codes,
ZIP sizes, and ZIP offsets use decimal strings to preserve 64-bit values.
Queries return promises and reject incomplete results. Always close the
archive. Deflated entries require the browser's raw DEFLATE stream support.

For APKS or XAPK files, call `variants()` first. Use
`openSet(new Device(35, ["arm64-v8a"], 420, ["fr-CA"]))` to select
members or `openSet(null, variantNumber, paths)` to choose explicitly.
The result contains `base`, `splits`, and `paths`. Close the set when
finished, then close the outer archive.

The TypeScript declarations in `kapk.d.mts` describe the remaining methods.
Signing information describes file structure only. The SDK does not verify
signatures or install APKs.
