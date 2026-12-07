"""Exercise a network slowdown against an AAR's real JNI, hardware decoder and GPU.

The paced HTTP source and picture consumer run only in a shell test process on the
device. No app is installed, device setting changed, or production pixel path added.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import zipfile

from run_native_rate_test import power_state
from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]
LIBRARIES = ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so')


def command(args, timeout=60):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError('command failed: ' + result.stdout.decode('utf-8', errors='replace')[-4000:])
    return result.stdout


def digest(path):
    hasher = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            hasher.update(chunk)
    return hasher.hexdigest()


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def analyze(text):
    phases = [(int(ms), int(phase)) for ms, phase in re.findall(r'^PHASE ms=(\d+) value=(\d+)', text, re.M)]
    samples = [(int(ms), int(pictures)) for ms, pictures in
               re.findall(r'^SAMPLE ms=(\d+) phase=-?\d+ percent=-?\d+ position_ms=-?\d+ pictures=(\d+)', text, re.M)]
    source = {name: (int(elapsed), int(probe_ms), int(sent)) for elapsed, probe_ms, name, sent in
              re.findall(r'^SOURCE_PHASE ms=(\d+) probe_ms=(\d+) name=(\w+) sent=(\d+)', text, re.M)}
    check('PROBE_FINISH' in text and 'SOURCE_DONE' in text, 'probe and source must finish')
    check(all(name in source for name in ('fast', 'slow', 'recovery')), 'all network phases must run')
    slow, recovery = source['slow'], source['recovery']
    check(15000 <= recovery[1] - slow[1] <= 21000, 'actual slow period must last 15–21 seconds')
    check(4096 <= recovery[2] - slow[2] <= 65536, 'slow period must continuously send limited data')
    check(slow[2] - source['fast'][2] >= 10_000_000, 'fast period must supply enough media')
    first_play = next((ms for ms, phase in phases if phase == 2), None)
    check(first_play is not None and first_play < 8000, 'initial playback must start within 8 seconds')
    interval = [(ms, frames) for ms, frames in samples if slow[1] + 1000 <= ms <= recovery[1] - 1000]
    check(len(interval) >= 10, 'need output samples throughout the slowdown')
    longest, still_since = 0, None
    for previous, current in zip(interval, interval[1:]):
        if current[1] == previous[1]:
            if still_since is None:
                still_since = previous[0]
            longest = max(longest, current[0] - still_since)
        else:
            still_since = None
    check(interval[-1][1] - interval[0][1] >= 250, 'video must continue delivering frames during the slowdown')
    check(longest < 4000, 'video output must not freeze for four seconds during the slowdown: ' + str(longest))
    after = [frames for ms, frames in samples if recovery[1] + 3000 <= ms <= recovery[1] + 8000]
    check(after and after[-1] > interval[-1][1] + 30, 'video must continue after network recovery')
    return {'first_play_ms': first_play, 'slow_start_ms': slow[1], 'recovery_ms': recovery[1],
            'slow_bytes': recovery[2] - slow[2], 'frames_during_slow': interval[-1][1] - interval[0][1],
            'longest_observed_freeze_ms': longest}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--fixture', type=Path, help='reuse the exact 5 Mbps/75 s fixture for a comparison')
    args = parser.parse_args()
    out = ROOT / 'build/verification/network-prefetch' / (time.strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    remote = '/data/local/tmp/playback-prefetch-' + out.name
    summary = {'artifact': str(args.artifact.resolve()), 'artifact_sha256': digest(args.artifact), 'device': args.device,
               'remote_test_directory': remote}
    adb = ['adb', '-s', args.device]
    try:
        fixture = args.fixture or out / 'fixture.mp4'
        if not args.fixture:
            command(['ffmpeg', '-v', 'error', '-nostdin', '-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=30',
                     '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '75',
                     '-c:v', 'libx264', '-preset', 'ultrafast', '-threads', '3', '-b:v', '5M', '-minrate', '5M',
                     '-maxrate', '5M', '-bufsize', '10M', '-x264-params', 'nal-hrd=cbr:force-cfr=1', '-g', '60',
                     '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '2', '-b:a', '128k', '-movflags', '+faststart', fixture], 180)
        info = json.loads(command(['ffprobe', '-v', 'error', '-show_entries', 'format=duration,size,bit_rate',
                                   '-show_entries', 'stream=codec_type,codec_name', '-of', 'json', fixture]))
        fmt = info['format']
        check(70 <= float(fmt['duration']) <= 80 and 4_500_000 <= int(fmt['bit_rate']) <= 6_000_000,
              'fixture must be a roughly 5 Mbps, 75 second video')
        check(any(x.get('codec_type') == 'audio' for x in info['streams']) and
              any(x.get('codec_type') == 'video' and x.get('codec_name') == 'h264' for x in info['streams']),
              'fixture must contain H.264 video and audio')
        summary.update(fixture=str(fixture.resolve()), fixture_sha256=digest(fixture), fixture_info=info)
        classes = out / 'classes'
        classes.mkdir()
        android_jar = args.sdk / 'platforms/android-35/android.jar'
        java = [ROOT / 'android/src/test/device/NativeStepSession.java',
                ROOT / 'android/src/test/device/NetworkPrefetchProbe.java', *sorted((ROOT / '.upstream/java').rglob('*.java'))]
        command(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android_jar, '-d', classes, *java], 90)
        jar = out / 'probe.jar'
        command([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', android_jar, '--output', jar,
                 *sorted(classes.rglob('*.class'))], 90)
        check(power_state(adb) == 'Awake', 'device must be awake before starting')
        command(adb + ['shell', 'mkdir', '-p', remote + '/ssl/certs'])
        with zipfile.ZipFile(args.artifact) as aar:
            for name in LIBRARIES:
                path = out / name
                path.write_bytes(aar.read('jni/arm64-v8a/' + name))
                command(adb + ['push', path, remote + '/' + name], 90)
                check(command(adb + ['shell', 'sha256sum', remote + '/' + name]).decode().split()[0] == digest(path),
                      'device library differs from AAR: ' + name)
            cert = out / 'ca-certificates.crt'
            cert.write_bytes(aar.read('assets/ssl/certs/ca-certificates.crt'))
            command(adb + ['push', cert, remote + '/ssl/certs/ca-certificates.crt'])
        command(adb + ['push', jar, remote + '/probe.jar'], 90)
        command(adb + ['push', fixture, remote + '/fixture.mp4'], 120)
        check(command(adb + ['shell', 'sha256sum', remote + '/fixture.mp4']).decode().split()[0] == digest(fixture),
              'device fixture differs')
        cmd = adb + ['shell', 'timeout', '-s', 'KILL', '75', 'env', 'LD_LIBRARY_PATH=' + remote,
                     'CLASSPATH=' + remote + '/probe.jar', 'app_process', '/system/bin',
                     'com.ai.playback.internal.NetworkPrefetchProbe', remote, 'fixture:' + remote + '/fixture.mp4',
                     '55', '20', '2097152', '18', '1024', '2097152']
        with keep_awake(adb) as wake_errors:
            process = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90)
            text = process.stdout.decode('utf-8', errors='replace')
            (out / 'device.log').write_text(text, encoding='utf-8')
            pid = re.search(r'PROBE_START pid=(\d+)', text)
            if pid:
                (out / 'logcat.log').write_bytes(command(adb + ['logcat', '-d', '--pid=' + pid[1], '-v', 'threadtime'], 30))
            check(process.returncode == 0, 'device probe failed; see device.log')
            check(not wake_errors and power_state(adb) == 'Awake', 'device did not stay awake')
            summary['metrics'] = analyze(text)
        summary['result'] = 'PASS'
    except BaseException as error:
        summary.update(result='FAIL', failure=repr(error))
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding='utf-8')
        print(json.dumps(summary, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
