"""Compile and run the bounded text-fetch worker concurrency probe on Android.

Uses a deterministic fake transport, installs no APK and does not change device
power settings. The real network transport must be verified separately.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid

from run_native_rate_test import power_state
from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def run(command, timeout):
    result = subprocess.run([str(item) for item in command], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stdout.decode('utf-8', errors='replace'))
    return result.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ndk', required=True, type=Path)
    parser.add_argument('--device', required=True)
    parser.add_argument('--recovery', action='store_true', help='verify subtitle confidence and source isolation')
    args = parser.parse_args()
    run_id = time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8]
    out = ROOT / 'build/verification/text-fetch-worker' / run_id
    out.mkdir(parents=True)
    binary = out / 'worker-test'
    adb = ['adb', '-s', args.device]
    result = {'result': 'IN_PROGRESS', 'device': args.device}
    print('verification_directory=' + str(out), flush=True)
    try:
        compiler = args.ndk / 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
        sources = [ROOT / 'android/src/main/cpp/session_text_fetch_worker.cpp']
        inputs = [ROOT / 'android/src/main/cpp/session_text_fetch_worker.h']
        if args.recovery:
            sources += [ROOT / 'android/src/main/cpp/session_subtitle_recovery.cpp',
                        ROOT / 'android/src/main/cpp/session_text_index.cpp',
                        ROOT / 'android/src/test/cpp/session_subtitle_recovery_test.cpp']
            inputs += [ROOT / 'android/src/main/cpp/session_subtitle_recovery.h',
                       ROOT / 'android/src/main/cpp/session_text_index.h']
        else:
            sources.append(ROOT / 'android/src/test/cpp/session_text_fetch_worker_test.cpp')
        inputs += sources
        result['source_sha256'] = {str(path): digest(path) for path in inputs}
        run([compiler, '-std=c++17', '-O1', '-Wall', '-Wextra', '-pthread', '-static-libstdc++',
             '-I' + str(ROOT / 'android/src/main/cpp'), *sources, '-o', binary], 60)
        result['binary_sha256'] = digest(binary)
        remote = '/data/local/tmp/playback-text-worker-' + run_id
        with keep_awake(adb) as errors:
            result['power_before'] = power_state(adb)
            if result['power_before'] != 'Awake':
                raise RuntimeError('device is not awake; no test started')
            run([*adb, 'push', binary, remote], 60)
            if run([*adb, 'shell', 'sha256sum', remote], 15).decode().split()[0] != result['binary_sha256']:
                raise RuntimeError('device binary digest mismatch')
            run([*adb, 'shell', 'chmod', '755', remote], 15)
            output = run([*adb, 'shell', 'timeout', '15', remote], 25)
            (out / 'device.log').write_bytes(output)
            result['power_after'] = power_state(adb)
            result['fingerprint'] = run([*adb, 'shell', 'getprop', 'ro.build.fingerprint'], 15).decode().strip()
            marker = b'SESSION_SUBTITLE_RECOVERY result=PASS' if args.recovery else b'SESSION_TEXT_FETCH_WORKER result=PASS'
            if marker not in output or errors or result['power_after'] != 'Awake':
                raise RuntimeError('probe or device wake verification failed')
        result['result'] = 'PASS'
    except Exception as failure:
        result['result'] = 'FAIL'
        result['failure'] = repr(failure)
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
