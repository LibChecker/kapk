import { execFileSync } from "node:child_process";
import { copyFile, mkdir, readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import { brotliCompressSync, gzipSync } from "node:zlib";

const require = createRequire(resolve("build/js/package.json"));
const webpack = require("webpack");
const input = resolve("build/dist/js/productionLibrary");
const output = resolve("build/sdk");
await mkdir(output, { recursive: true });
const compiler = webpack({
  mode: "production",
  entry: resolve(input, "kapk.mjs"),
  target: ["web", "es2020"],
  output: {
    path: output,
    filename: "kapk.mjs",
    library: { type: "module" },
    module: true,
  },
  experiments: { outputModule: true },
  performance: false,
  devtool: false,
});
try {
  const stats = await new Promise((done, fail) => {
    compiler.run((error, stats) => error ? fail(error) : done(stats));
  });
  if (stats.hasErrors() || stats.hasWarnings()) {
    throw new Error(stats.toString({ all: false, errors: true, warnings: true }));
  }
} finally {
  await new Promise((done, fail) => compiler.close(error => error ? fail(error) : done()));
}
await copyFile(resolve(input, "kapk.d.mts"), resolve(output, "kapk.d.mts"));
for (const name of ["package.json", "README.md", "NOTICE", "THIRD_PARTY_LICENSE.txt"]) {
  await copyFile(resolve("sdk", name), resolve(output, name));
}
const data = await readFile(resolve(output, "kapk.mjs"));
console.log(`ES module ${data.length} bytes, gzip ${gzipSync(data).length}, Brotli ${brotliCompressSync(data).length}`);
execFileSync("npm", ["pack", "--ignore-scripts", "--pack-destination", ".."], { cwd: output, stdio: "inherit" });
