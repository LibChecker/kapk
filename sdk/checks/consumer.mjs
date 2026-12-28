import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { Device, open, openBytes } from "@libchecker/kapk";

const bytes = await readFile(process.argv[2]);
const apk = await openBytes(bytes);
try {
  const basic = await apk.readManifest();
  assert.equal(basic.versionCode, "8589934634");
  assert.equal(basic.packageName, "dev.kapk.fixture");
  assert.equal((await apk.readManifest(true)).components.length, 5);
  assert.equal(await apk.resolveString(basic.labelId, "fr"), "Application");
  assert.equal((await apk.entries()).length, 3);
  const xml = await apk.readEntry("AndroidManifest.xml");
  assert(xml instanceof Uint8Array);
  assert.equal(xml[0], 3);
  await assert.rejects(apk.readEntry("missing"));
} finally {
  apk.close();
}
await assert.rejects(apk.entries());
await assert.rejects(openBytes(new Uint8Array([1, 2])));
console.log("Installed npm package passed the APK checks.");

if (process.argv[3]) {
  const outer = await open(new Blob([await readFile(process.argv[3])]));
  try {
    const group = await outer.openSet(new Device(35, ["arm64-v8a"], 420, ["fr-CA"]));
    try {
      assert.equal(group.paths.length, 3);
      const manifest = await group.base.readManifest();
      assert.equal(await group.resolveString(manifest.labelId, "fr"), "Application");
      const classes = await group.base.classDescriptors();
      assert.deepEqual(classes, ["Ldev/kapk/fixture/Example;"]);
      const libs = await Promise.all(group.splits.map(async split => {
        const lib = (await split.nativeLibraries())[0];
        if (lib) return (await split.readElf(lib.path)).soname;
      }));
      assert.deepEqual(libs.filter(Boolean), ["libexample.so"]);
    } finally {
      group.close();
    }
  } finally {
    outer.close();
  }
  console.log("Installed npm package passed the bundletool checks.");
}
