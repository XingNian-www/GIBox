#!/usr/bin/env python3
"""Linux Vulkan ASTC integration test. Uses the embedded shader as built, never regenerates it.

Run python3 tools/test_vk_astc.py [--bench 5]. Requires a Vulkan ICD (lavapipe works),
Vulkan headers and the same astcenc sources as the app. Override VULKAN_INCLUDE_DIR
or ASTCENC_SOURCE to point to the directories containing vulkan/ or astcenc.h.
"""
import argparse
import os
from pathlib import Path
import platform
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / 'app/src/main/cpp'


def headers():
    sdk = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', '/opt/android-sdk')))
    candidates = [Path('/usr/include'), Path('/usr/local/include')]
    candidates += sorted(sdk.glob('ndk/*/toolchains/llvm/prebuilt/linux-*/sysroot/usr/include'), reverse=True)
    if 'VULKAN_INCLUDE_DIR' in os.environ:
        candidates = [Path(os.environ['VULKAN_INCLUDE_DIR']).resolve()]
    for folder in candidates:
        if (folder / 'vulkan/vulkan_core.h').is_file():
            return folder
    raise SystemExit('Set VULKAN_INCLUDE_DIR to the include directory containing vulkan/vulkan_core.h')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bench', type=int, default=0, metavar='N', help='timed iterations per case after warmup')
    args = parser.parse_args()
    if args.bench < 0:
        parser.error('--bench must be nonnegative')
    arm = Path(os.environ.get('ASTCENC_SOURCE', ROOT.parent / 'deps/astc-code/Source')).resolve()
    sources = sorted(p for p in arm.glob('astcenc_*.cpp') if 'cli' not in p.name)
    if not sources or not (arm / 'astcenc.h').is_file():
        parser.error('set ASTCENC_SOURCE to the astcenc Source directory')
    inc = headers()
    arch = platform.machine().lower()
    with tempfile.TemporaryDirectory(prefix='gibox-vk-astc-') as tmp:
        # Do not add the whole Android sysroot to a host compiler's include path.
        for subdir in ('vulkan', 'vk_video'):
            if (inc / subdir).is_dir():
                (Path(tmp) / subdir).symlink_to(inc / subdir, target_is_directory=True)
        exe = Path(tmp) / 'vk_astc_test'
        cmd = [os.environ.get('CXX', 'c++'), '-std=c++17', '-O2', '-Wall', '-Wextra',
               '-I', CPP, '-I', arm, '-I', tmp, '-DASTCENC_AVX=0', '-DASTCENC_POPCNT=0',
               '-DASTCENC_F16C=0', '-DASTCENC_SSE=' + ('20' if arch in ('amd64', 'x86_64') else '0'),
               '-DASTCENC_NEON=' + ('1' if arch in ('arm64', 'aarch64') else '0'),
               *sources, ROOT / 'tests/vk_astc_test.cpp', CPP / 'astc.cpp', '-ldl', '-pthread', '-o', exe]
        if subprocess.run(cmd).returncode:
            return 1
        failed = False
        # Singleton initialization samples the environment once. Run both even on failure.
        for mode in ('vulkan', 'cpu'):
            env = os.environ.copy()
            env['GIBOX_DISABLE_GPU_ASTC'] = '1' if mode == 'cpu' else '0'
            print(f'=== {mode} ===', flush=True)
            result = subprocess.run([exe, mode, str(args.bench)], env=env)
            if result.returncode:
                print(f'{mode} failed (exit {result.returncode})', flush=True)
                failed = True
        return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
