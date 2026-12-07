"""Test queued subtitle-frame probes on real Android GStreamer pads."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid
import zipfile

from run_native_rate_test import power_state
from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=90):
    result = subprocess.run([str(x) for x in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout, check=True)
    return result.stdout


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, required=True)
    args = parser.parse_args()
    out = ROOT / 'build/verification/subtitle-positions' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    result = {'result': 'IN_PROGRESS', 'device': args.device, 'artifact_sha256': digest(args.artifact)}
    adb = ['adb', '-s', args.device]
    try:
        with zipfile.ZipFile(args.artifact) as artifact:
            for name in ('libgstreamer_android.so', 'libplayback_native.so', 'libc++_shared.so'):
                (out / name).write_bytes(artifact.read('jni/arm64-v8a/' + name))
        ndk = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin'
        gst = ROOT / '.upstream/android/arm64'
        include = [ROOT / 'android/src/main/cpp', gst / 'include/gstreamer-1.0',
                   gst / 'include/glib-2.0', gst / 'lib/glib-2.0/include']
        sources = [ROOT / 'android/src/test/cpp/session_subtitle_positions_test.cpp',
                   ROOT / 'android/src/main/cpp/session_resume_position.cpp']
        result['source_sha256'] = {str(p.relative_to(ROOT)): digest(p) for p in [*sources,
            ROOT / 'android/src/main/cpp/session_subtitle_positions.h',
            ROOT / 'android/src/main/cpp/session_resume_position.h']}
        run([ndk / 'aarch64-linux-android26-clang++.cmd', '-std=c++17', '-O1', '-Wall', '-Wextra', '-Werror',
             '-shared', '-fPIC', *[item for path in include for item in ('-I', path)], *sources,
             '-L', out, '-lgstreamer_android', '-o', out / 'libsubtitle_positions_test.so'])
        classes = out / 'classes'
        classes.mkdir()
        java = [ROOT / 'android/src/test/device/SubtitlePositionsProbe.java', *sorted((ROOT / '.upstream/java').rglob('*.java'))]
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', args.sdk / 'platforms/android-35/android.jar',
             '-d', classes, *java])
        run([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', args.sdk / 'platforms/android-35/android.jar',
             '--output', out / 'probe.jar', *sorted(classes.rglob('*.class'))])
        remote = '/data/local/tmp/playback-subtitle-positions-' + out.name
        with keep_awake(adb) as wake_errors:
            result['power_before'] = power_state(adb)
            if result['power_before'] != 'Awake':
                raise RuntimeError('device not awake before test')
            run([*adb, 'shell', 'mkdir', '-p', remote])
            for name in ('libgstreamer_android.so', 'libplayback_native.so', 'libc++_shared.so',
                         'libsubtitle_positions_test.so', 'probe.jar'):
                path = out / name
                run([*adb, 'push', path, remote + '/' + name])
                actual = run([*adb, 'shell', 'sha256sum', remote + '/' + name]).decode().split()[0]
                if actual != digest(path):
                    raise RuntimeError('device input mismatch: ' + name)
            execution = subprocess.run([*adb, 'shell', 'timeout', '30', 'env', 'LD_LIBRARY_PATH=' + remote,
                'CLASSPATH=' + remote + '/probe.jar', 'app_process', '/system/bin',
                'com.ai.playback.probe.SubtitlePositionsProbe', remote], stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, timeout=40)
            (out / 'device.log').write_bytes(execution.stdout)
            if execution.returncode or b'SESSION_SUBTITLE_POSITIONS result=PASS' not in execution.stdout:
                raise RuntimeError('test failed; see device.log')
            result['power_after'] = power_state(adb)
            if wake_errors or result['power_after'] != 'Awake':
                raise RuntimeError('device keep-awake failed: ' + str(wake_errors))
        result['result'] = 'PASS'
    except Exception as failure:
        result['result'] = 'FAIL'
        result['failure'] = repr(failure)
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print(json.dumps(result), flush=True)


if __name__ == '__main__':
    main()
