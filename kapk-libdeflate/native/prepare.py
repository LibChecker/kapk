"""Fetch one immutable upstream revision and apply the audited progress patch."""
import hashlib
import json
from pathlib import Path
import subprocess
import tarfile

root = Path(__file__).resolve().parent.parent
archive = root / 'build/download/libdeflate-1.27.tar.gz'
source = root / 'build/libdeflate-1.27'
digest = 'ba2050017be82bac2b18b0bb0e27f1991fc2365cbe5ad5582e05371c617ab1cb'
archive.parent.mkdir(parents=True, exist_ok=True)
if not archive.exists() or hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
    subprocess.run(['curl', '-fsSL', '--retry', '3', '--max-time', '120',
                    'https://codeload.github.com/ebiggers/libdeflate/tar.gz/refs/tags/v1.27',
                    '-o', archive], check=True)
if hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
    raise SystemExit('Unexpected libdeflate 1.27 archive digest')
with tarfile.open(archive) as tar:
    tar.extractall(source.parent, filter='data')
subprocess.run(['git', 'apply', '--unidiff-zero', root / 'native/progress.patch'],
               cwd=source, check=True)
if 'kapk_due' not in (source / 'lib/decompress_template.h').read_text():
    raise SystemExit('Patch was not applied')

# Native KLIBs don't carry JVM-style resources. Embed the license in the object
# file too, including when clients link the standalone static Apple framework.
license_text = (root / 'src/commonMain/resources/META-INF/LICENSE-libdeflate').read_text()
(source / 'kapk_license.h').write_text(
    '__attribute__((used)) static const char kapk_notice[] = ' + json.dumps(license_text) + ';\n')
