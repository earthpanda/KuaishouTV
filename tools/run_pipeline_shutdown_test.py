"""Exercise bounded pipeline shutdown against actual Android GStreamer elements.

Builds an isolated JNI probe using the requested AAR's GStreamer library; does
not install an application or change the player's production pipeline.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import uuid
import zipfile

from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=90):
    result = subprocess.run([str(value) for value in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f'{args[0]} exited {result.returncode}: {result.stdout.decode(errors="replace")}')
    return result.stdout.decode('utf-8', errors='replace')


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, required=True)
    args = parser.parse_args()
    out = ROOT / 'build/verification/pipeline-shutdown' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    native = ROOT / 'android/src/test/cpp/pipeline_shutdown_test.cpp'
    java = ROOT / 'android/src/test/device/PipelineShutdownProbe.java'
    header = ROOT / 'android/src/main/cpp/pipeline_shutdown.h'
    result = {'result': 'FAIL', 'device': args.device, 'artifact_sha256': digest(args.artifact),
              'header_sha256': digest(header), 'native_test_sha256': digest(native),
              'java_test_sha256': digest(java)}
    try:
        with zipfile.ZipFile(args.artifact) as aar:
            for name in ('libc++_shared.so', 'libgstreamer_android.so'):
                (out / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
            (out / 'sdk-classes.jar').write_bytes(aar.read('classes.jar'))
        gst_classes = out / 'gst-classes'
        with zipfile.ZipFile(out / 'sdk-classes.jar') as sdk_classes:
            for name in sdk_classes.namelist():
                if name.startswith('org/freedesktop/gstreamer/') and name.endswith('.class'):
                    sdk_classes.extract(name, gst_classes)
        classes = out / 'probe-classes'
        classes.mkdir()
        android_jar = args.sdk / 'platforms/android-35/android.jar'
        compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
        gst = ROOT / '.upstream/android/arm64'
        probe_lib = out / 'libpipeline_shutdown_test.so'
        run([compiler, '-std=c++17', '-shared', '-fPIC', '-Wall', '-Wextra', '-Werror', '-static-libstdc++',
             '-I', gst / 'include/gstreamer-1.0', '-I', gst / 'include/glib-2.0',
             '-I', gst / 'lib/glib-2.0/include', native, out / 'libgstreamer_android.so', '-llog', '-o', probe_lib])
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp',
             os.pathsep.join(str(path) for path in (android_jar, out / 'sdk-classes.jar')), '-d', classes, java])
        probe_jar = out / 'probe.jar'
        run([args.sdk / 'build-tools/35.0.0/d8.bat', '--min-api', '26', '--lib', android_jar,
             '--output', probe_jar, *classes.rglob('*.class'), *gst_classes.rglob('*.class')])
        adb = ['adb', '-s', args.device]
        remote = '/data/local/tmp/playback-pipeline-shutdown-' + out.name
        result['remote'] = remote
        with keep_awake(adb) as wake_errors:
            if 'mWakefulness=Awake' not in run(adb + ['shell', 'dumpsys', 'power']):
                raise RuntimeError('device is not awake')
            run(adb + ['shell', 'mkdir', '-p', remote])
            for path in (out / 'libc++_shared.so', out / 'libgstreamer_android.so', probe_lib, probe_jar):
                run(adb + ['push', path, remote + '/' + path.name])
                if run(adb + ['shell', 'sha256sum', remote + '/' + path.name]).split()[0] != digest(path):
                    raise RuntimeError('device input digest mismatch: ' + path.name)
            output = run(adb + ['shell', 'timeout', '30', 'env', 'LD_LIBRARY_PATH=' + remote,
                                'CLASSPATH=' + remote + '/probe.jar', 'app_process', '/system/bin',
                                'com.ai.playback.probe.PipelineShutdownProbe', remote], timeout=45)
            (out / 'device.log').write_text(output, encoding='utf-8')
            if 'PIPELINE_SHUTDOWN result=PASS' not in output:
                raise RuntimeError('test did not reach success marker')
            if 'mWakefulness=Awake' not in run(adb + ['shell', 'dumpsys', 'power']):
                raise RuntimeError('device was not awake after test')
        if wake_errors:
            raise RuntimeError('wake helper failed: ' + repr(wake_errors))
        result['result'] = 'PASS'
    except Exception as error:
        result['failure'] = repr(error)
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print(json.dumps(result), flush=True)


if __name__ == '__main__':
    main()
