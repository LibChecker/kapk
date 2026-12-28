import { Device, open, openBytes, type Archive, type Manifest } from "@libchecker/kapk";

export async function packageName(file: File): Promise<string> {
  const archive: Archive = await open(file);
  try {
    const manifest: Manifest = await archive.readManifest(true);
    return manifest.packageName;
  } finally {
    archive.close();
  }
}

export async function splitNames(bytes: Uint8Array): Promise<string[]> {
  const archive = await openBytes(bytes);
  try {
    const group = await archive.openSet(new Device(35, ["arm64-v8a"], 420, ["fr-CA"]));
    try {
      return group.paths;
    } finally {
      group.close();
    }
  } finally {
    archive.close();
  }
}
