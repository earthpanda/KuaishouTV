"""Verify actual AAR Kotlin/JNI/GPU screenshots; silent output.

Default shell ART needs no installation. --app-demo explicitly installs the isolated test
Demo to exercise an adopting project's real MediaStore writer; never installs its business APK.

Requires an awake arm64 device, Android SDK 35 build tools, ffmpeg, Pillow, and the Gradle-resolved
Kotlin/coroutines runtime. Saves independent PNG comparisons and source/artifact hashes under build/.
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

from PIL import Image, ImageChops, ImageStat

ROOT = Path(__file__).resolve().parents[1]


def run(command, timeout=90):
    result = subprocess.run(list(map(str, command)), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    output = result.stdout.decode('utf-8', errors='replace')
    if result.returncode:
        raise RuntimeError(f'{command[0]} failed ({result.returncode})\n{output}')
    return output


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--writer-jar', type=Path, help='Optional compiled adopting-project jar, to verify its actual FramePngWriter')
    parser.add_argument('--app-demo', action='store_true', help='Install/run isolated capture Demo with real MediaStore identity; requires --writer-jar')
    args = parser.parse_args()
    if bool(args.writer_jar) != args.app_demo:
        parser.error('--writer-jar and --app-demo must be used together; MediaStore requires a real application identity')
    run_id = time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8]
    output = ROOT / 'build/verification/frame-capture' / run_id
    output.mkdir(parents=True)
    adb = ['adb', '-s', args.device]
    power = run(adb + ['shell', 'dumpsys', 'power'])
    if 'mWakefulness=Awake' not in power:
        raise RuntimeError('Keep the device awake; no test or device-setting change was made.')
    with zipfile.ZipFile(args.artifact) as aar:
        (output / 'sdk.jar').write_bytes(aar.read('classes.jar'))
        for name in ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so'):
            (output / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
    cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'caches/modules-2/files-2.1'
    dependencies = []
    for group, name, version in [('org.jetbrains.kotlin', 'kotlin-stdlib', '2.3.10'),
            ('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.7.3'),
            ('org.jetbrains.kotlinx', 'kotlinx-coroutines-android', '1.7.3')]:
        matches = list((cache / group / name / version).glob(f'*/{name}-{version}.jar'))
        if len(matches) != 1:
            raise RuntimeError(f'Expected one resolved runtime jar: {group}:{name}:{version}')
        dependencies.append(matches[0])
    android_jar = args.sdk / 'platforms/android-35/android.jar'
    if args.writer_jar:
        writer = output / 'writer.jar'
        with zipfile.ZipFile(args.writer_jar) as original, zipfile.ZipFile(writer, 'w') as subset:
            for name in original.namelist():
                if name.startswith('com/ai/justsoso/support/media/') and name.endswith('.class'):
                    subset.writestr(name, original.read(name))
            assert subset.namelist(), 'provided jar does not contain the real media writer'
        dependencies.append(writer)
    build_tools = args.sdk / 'build-tools/35.0.0'
    classes = output / 'classes'
    classes.mkdir()
    source = ROOT / 'android/src/test/device/FrameCaptureShell.java'
    run(['javac', '-encoding', 'UTF-8', '--release', '17', '-cp', os.pathsep.join(map(str,
        [android_jar, output / 'sdk.jar', *dependencies])), '-d', classes, source,
        ROOT / 'android/src/test/device/FrameCaptureActivity.java'])
    jar = output / 'capture.jar'
    run([build_tools / 'd8.bat', '--min-api', '26', '--lib', android_jar, '--output', jar,
        output / 'sdk.jar', *dependencies, *sorted(classes.rglob('*.class'))])
    # Four fixed, unequal colors reveal vertical inversion, channel order and rotation mistakes.
    fixture = output / 'capture.mp4'
    run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
        'color=c=red:size=320x240:rate=25,drawbox=x=160:y=0:w=160:h=120:c=lime:t=fill,'
        'drawbox=x=0:y=120:w=160:h=120:c=blue:t=fill,drawbox=x=160:y=120:w=160:h=120:c=yellow:t=fill',
        '-t', '2', '-c:v', 'libx264', '-bf', '2', '-g', '25', '-pix_fmt', 'yuv420p', fixture])
    run(['ffmpeg', '-v', 'error', '-display_rotation', '90', '-i', fixture, '-c', 'copy', output / 'capture-rotate.mp4'])
    rotation = json.loads(run(['ffprobe', '-v', 'error', '-show_entries', 'stream_side_data=rotation',
        '-of', 'json', output / 'capture-rotate.mp4']))
    assert any(abs(side.get('rotation', 0)) == 90 for stream in rotation['streams']
        for side in stream.get('side_data_list', [])), 'rotation fixture must contain a real display matrix'
    remote = '/data/local/tmp/playback-capture-' + uuid.uuid4().hex[:12]
    run(adb + ['shell', 'mkdir', '-p', remote])
    for name in ('capture.jar', 'libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so', 'capture.mp4', 'capture-rotate.mp4'):
        run(adb + ['push', output / name, remote + '/' + name])
    if args.app_demo:
        manifest = output / 'AndroidManifest.xml'
        manifest.write_text('''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.ai.playback.ratetest">
          <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
          <application android:debuggable="true" android:extractNativeLibs="true" android:label="Playback Capture Test"
            android:icon="@android:drawable/ic_menu_camera">
            <activity android:name="com.ai.playback.capturetest.FrameCaptureActivity" android:exported="true" android:screenOrientation="portrait">
              <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
            </activity></application></manifest>''', encoding='utf-8')
        unsigned, signed = output / 'capture-unsigned.apk', output / 'capture-test.apk'
        run([build_tools / 'aapt2.exe', 'link', '-I', android_jar, '--manifest', manifest, '-o', unsigned])
        with zipfile.ZipFile(unsigned, 'a') as apk, zipfile.ZipFile(jar) as dex:
            apk.writestr('classes.dex', dex.read('classes.dex'))
            for name in ('capture.mp4', 'capture-rotate.mp4'):
                apk.write(output / name, 'assets/' + name)
            for name in ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so'):
                apk.write(output / name, 'lib/arm64-v8a/' + name)
        run([build_tools / 'apksigner.bat', 'sign', '--ks', Path.home() / '.android/debug.keystore',
            '--ks-pass', 'pass:android', '--out', signed, unsigned])
        run(adb + ['install', '--no-incremental', '-r', signed], timeout=90)
        package = 'com.ai.playback.ratetest'
        run(adb + ['shell', 'am', 'force-stop', package])
        # Only the Demo's own prior completion marker, never user media or app data.
        run(adb + ['shell', 'run-as', package, 'rm', '-f', 'files/capture.status'])
        run(adb + ['shell', 'am', 'start', '-W', '-n', package + '/com.ai.playback.capturetest.FrameCaptureActivity'])
        deadline = time.monotonic() + 90
        status = b''
        try:
            while time.monotonic() < deadline:
                status = subprocess.run(adb + ['exec-out', 'run-as', package, 'cat', 'files/capture.status'],
                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout.strip()
                if status in (b'PASS', b'FAIL'):
                    break
                time.sleep(0.3)
            result = subprocess.run(adb + ['exec-out', 'run-as', package, 'cat', 'files/capture.log'],
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=10)
            log = result.stdout.decode('utf-8', errors='replace')
            result.returncode = 0 if status == b'PASS' else 1
        finally:
            run(adb + ['shell', 'am', 'force-stop', package])
    else:
        # Build/push can outlast the device's screen timeout. Wake immediately before the
        # timed GPU section without changing the user's persistent power/timeout settings.
        run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'])
        command = adb + ['shell', 'env', 'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/capture.jar',
            'app_process', '/system/bin', 'com.ai.playback.capturetest.FrameCaptureShell', remote]
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
        log = result.stdout.decode('utf-8', errors='replace')
    (output / 'device.log').write_text(log, encoding='utf-8')
    print(log, flush=True)
    if result.returncode or 'PASS: production Kotlin/JNI hardware GPU frame capture' not in log:
        raise RuntimeError('Capture acceptance failed: ' + str(output / 'device.log'))
    if args.writer_jar:
        assert 'PASS: actual app FramePngWriter MediaStore' in log and 'PASS: app PNG save cancellation' in log
    if 'mWakefulness=Awake' not in run(adb + ['shell', 'dumpsys', 'power']):
        raise RuntimeError('Device slept; GPU timing evidence is not accepted.')
    checks = []
    for name, source_name, gray in [('color', 'capture.mp4', False), ('paused-effect', 'capture.mp4', False),
            ('gray', 'capture.mp4', True), ('rotated', 'capture-rotate.mp4', False)]:
        if args.app_demo:
            image = subprocess.run(adb + ['exec-out', 'run-as', package, 'cat', 'files/' + name + '.png'],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10, check=True).stdout
            (output / (name + '.png')).write_bytes(image)
        else:
            run(adb + ['pull', remote + '/' + name + '.png', output / (name + '.png')])
        reference = output / (name + '-ffmpeg.png')
        run(['ffmpeg', '-v', 'error', '-i', output / source_name, '-frames:v', '1', reference])
        image = Image.open(output / (name + '.png')).convert('RGB')
        expected = Image.open(reference).convert('RGB')
        if gray:
            # Oracle is the documented shader coefficients, applied to an independently decoded image.
            expected = expected.convert('L', (0.299, 0.587, 0.114, 0)).convert('RGB')
        if image.size != expected.size:
            raise AssertionError(f'{name}: size {image.size} != independent reference {expected.size}')
        error = sum(ImageStat.Stat(ImageChops.difference(image, expected)).mean) / 3
        if error > 4:
            raise AssertionError(f'{name}: mean channel error {error:.4f} > 4 against FFmpeg')
        checks.append({'name': name, 'size': image.size, 'mean_channel_error': error,
            'png_sha256': digest(output / (name + '.png'))})
    assert digest(output / 'color.png') == digest(output / 'paused-effect.png'), 'paused filter parameter must not recolor old frame'
    evidence = {'run_id': run_id, 'device': args.device, 'artifact': str(args.artifact),
        'artifact_sha256': digest(args.artifact), 'test_source_sha256': digest(source), 'remote': remote,
        'libraries': {p.name: digest(p) for p in output.glob('*.so')}, 'pixel_checks': checks,
        'writer_jar': str(args.writer_jar) if args.writer_jar else None,
        'writer_jar_sha256': digest(args.writer_jar) if args.writer_jar else None,
        'result': 'PASS', 'scope': 'actual production Kotlin NativeSession, JNI, hardware decoder/GPU, Bitmap/PNG; '
            + ('actual MediaStore writer; business UI not installed' if args.writer_jar else 'MediaStore/UI not tested')}
    (output / 'result.json').write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding='utf-8')
    print('PASS: independent FFmpeg screenshot comparisons; evidence=' + str(output), flush=True)


if __name__ == '__main__':
    main()
