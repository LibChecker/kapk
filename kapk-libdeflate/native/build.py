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


def android(dest, min_sdk):
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
    ndk = Path(os.environ.get('ANDROID_NDK_HOME', sdk / 'ndk/27.0.12077973'))
    tools = next((ndk / 'toolchains/llvm/prebuilt').glob('*/bin'))
    suffix = '.exe' if platform.system() == 'Windows' else ''
    for abi, triple in [('arm64-v8a', 'aarch64'), ('armeabi-v7a', 'armv7a'),
                        ('x86', 'i686'), ('x86_64', 'x86_64')]:
        target = triple + ('-linux-androideabi' if abi == 'armeabi-v7a' else '-linux-android') + str(min_sdk)
        lib = dest / abi / 'libkapk_deflate.so'
        lib.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([tools / ('clang' + suffix), '--target=' + target, *jni,
                        '-fPIC', '-fstack-protector-strong', '-D_FORTIFY_SOURCE=2',
                        '-Wl,-soname,' + lib.name, '-Wl,-z,max-page-size=16384',
                        '-Wl,-z,relro,-z,now,--no-undefined', '-s', '-o', lib], check=True)


def zig():
    if 'KAPK_ZIG' in os.environ:
        return os.environ['KAPK_ZIG']
    try:
        import ziglang
    except ImportError:
        return 'zig'
    return Path(ziglang.__file__).parent / ('zig.exe' if os.name == 'nt' else 'zig')


def jvm(dest, java_home):
    include = Path(java_home) / 'include'
    # All desktop targets are 64-bit. JDK jni_md.h on macOS/Linux uses the
    # same JNI scalar widths and C calling convention. Windows needs dllexport.
    host = platform.system()
    md = {'Darwin': 'darwin', 'Linux': 'linux', 'Windows': 'win32'}[host]
    flags = [*jni, '-I' + str(include), '-I' + str(include / md)]
    for target, triple, name in [
        ('linux-amd64', 'x86_64-linux-gnu.2.19', 'libkapk_deflate.so'),
        ('linux-aarch64', 'aarch64-linux-gnu.2.25', 'libkapk_deflate.so'),
        ('windows-amd64', 'x86_64-windows-gnu', 'kapk_deflate.dll'),
        ('macos-amd64', 'x86_64-apple-macos11', 'libkapk_deflate.dylib'),
        ('macos-aarch64', 'arm64-apple-macos11', 'libkapk_deflate.dylib'),
    ]:
        if host != 'Darwin' and target.startswith('macos'):
            continue
        if host == 'Windows' and not target.startswith('windows'):
            continue
        lib = dest / 'io/github/libchecker/kapk/natives' / target / name
        lib.parent.mkdir(parents=True, exist_ok=True)
        if target.startswith('macos'):
            toolchain = ['xcrun', 'clang', '-target', triple, '-Wl,-x']
        else:
            toolchain = [zig(), 'cc', '-target', triple, '-s']
            if target.startswith('windows') and host != 'Windows':
                toolchain += ['-DJNIEXPORT=__declspec(dllexport)']
        subprocess.run([*toolchain, *flags, '-o', lib], check=True)
        for implib in lib.parent.glob('*.lib'):
            implib.unlink()
        print('Built', target, lib.stat().st_size, flush=True)


def static(dest, target):
    dest.mkdir(parents=True, exist_ok=True)
    triples = {
        'mingwX64': 'x86_64-windows-gnu',
        'linuxX64': 'x86_64-linux-gnu.2.19',
        'linuxArm64': 'aarch64-linux-gnu.2.25',
    }
    apple = {
        'macosArm64': ('macosx', 'arm64-apple-macos11'),
        'iosArm64': ('iphoneos', 'arm64-apple-ios15'),
        'iosSimulatorArm64': ('iphonesimulator', 'arm64-apple-ios15-simulator'),
    }
    if target in triples:
        compiler = [zig(), 'cc', '-target', triples[target], '-g0']
        archiver = [zig(), 'ar']
    else:
        sdk, triple = apple[target]
        compiler = ['xcrun', '--sdk', sdk, 'clang', '-target', triple]
        archiver = ['xcrun', 'ar']
    obj = dest / 'decoder.o'
    subprocess.run([*compiler, *common, '-DKAPK_STATIC', '-fPIC', '-c', src / 'decoder.c', '-o', obj], check=True)
    subprocess.run([*archiver, 'rcs', dest / 'libkapk_deflate.a', obj], check=True)


if __name__ == '__main__':
    mode, dest, *args = sys.argv[1:]
    if mode == 'android':
        android(Path(dest), int(args[0]))
    elif mode == 'static':
        static(Path(dest), args[0])
    elif mode == 'jvm':
        jvm(Path(dest), args[0])
    else:
        raise SystemExit('Unexpected target ' + mode)
