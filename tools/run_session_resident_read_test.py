"""Test actual and simulated nonblocking cache reads on one Android device.

Compiles the current byte-cache source into an isolated test executable; this
does not build or replace the SDK AAR, install an app, or change device settings.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid

from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]


def run(args):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=60, check=True)
    return result.stdout.decode('utf-8', errors='replace')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', required=True, type=Path)
    parser.add_argument('--device', required=True)
    args = parser.parse_args()
    output = ROOT / 'build/verification/resident-read' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    output.mkdir(parents=True)
    print('verification_directory=' + str(output), flush=True)
    compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
    source = ROOT / 'android/src/main/cpp/session_byte_cache.cpp'
    test = ROOT / 'android/src/test/cpp/session_resident_read_test.cpp'
    binary = output / 'resident-read-test'
    remote = '/data/local/tmp/playback-resident-read-' + output.name
    adb = ['adb', '-s', args.device]
    result = {'result': 'FAIL', 'device': args.device, 'source_sha256': sha(source),
              'test_sha256': sha(test), 'remote': remote}
    try:
        run([compiler, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             source, test, '-Wl,--wrap=syscall', '-o', binary])
        result['binary_sha256'] = sha(binary)
        with keep_awake(adb) as wake_errors:
            result['power_before'] = run(adb + ['shell', 'dumpsys', 'power'])
            assert 'mWakefulness=Awake' in result['power_before'], 'device is not awake'
            run(adb + ['push', binary, remote])
            actual = run(adb + ['shell', 'sha256sum', remote]).split()[0]
            assert actual == result['binary_sha256'], 'device binary does not match'
            run(adb + ['shell', 'chmod', '700', remote])
            log = run(adb + ['shell', remote])
            (output / 'device.log').write_text(log, encoding='utf-8')
            assert 'READ_COMPLETE_RETRY result=PASS' in log, 'test did not finish'
            result['power_after'] = run(adb + ['shell', 'dumpsys', 'power'])
            assert 'mWakefulness=Awake' in result['power_after'], 'device is not awake after the test'
        assert not wake_errors, 'device wake helper failed: ' + repr(wake_errors)
        result['result'] = 'PASS'
    except Exception as error:
        result['failure'] = repr(error)
        raise
    finally:
        # Do not persist unrelated dumpsys details in the evidence summary.
        for key in ('power_before', 'power_after'):
            if key in result:
                result[key] = 'Awake' if 'mWakefulness=Awake' in result[key] else 'not Awake'
        (output / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print(json.dumps(result), flush=True)


if __name__ == '__main__':
    main()
