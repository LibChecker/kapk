"""Build kapk's raw DEFLATE adapter. Never link the system libdeflate."""
from pathlib import Path
import os
import platform
import subprocess
import sys

root = Path(__file__).resolve().parent.parent
src = root / 'native'
common = ['-std=c11', '-O3', '-fvisibility=hidden', '-DNDEBUG', '-I' + str(root / 'build/libdeflate-1.27')]
jni = [*common, '-shared', str(src / 'decoder.c'), str(src / 'jni.c')]


def android(dest):
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
    ndk = Path(os.environ.get('ANDROID_NDK_HOME', sdk / 'ndk/27.0.12077973'))
    tools = next((ndk / 'toolchains/llvm/prebuilt').glob('*/bin'))
    suffix = '.exe' if platform.system() == 'Windows' else ''
    for abi, triple in [('arm64-v8a', 'aarch64'), ('armeabi-v7a', 'armv7a'),
                        ('x86', 'i686'), ('x86_64', 'x86_64')]:
        target = triple + ('-linux-androideabi26' if abi == 'armeabi-v7a' else '-linux-android26')
        lib = dest / abi / 'libkapk_deflate.so'
        lib.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([tools / ('clang' + suffix), '--target=' + target, *jni,
                        '-fPIC', '-fstack-protector-strong', '-D_FORTIFY_SOURCE=2',
                        '-Wl,-soname,' + lib.name, '-Wl,-z,max-page-size=16384',
                        '-Wl,-z,relro,-z,now,--no-undefined', '-s', '-o', lib], check=True)


if __name__ == '__main__':
    mode, dest = sys.argv[1:]
    if mode != 'android':
        raise SystemExit('Unexpected target ' + mode)
    android(Path(dest))
