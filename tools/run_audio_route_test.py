"""Exercise AAudio device-disconnect recovery with the debug SDK, without installing an app.

The isolated process injects an AAudio error through a debug-only JNI test hook;
it uses the actual SDK sink and hardware/GPU playback but does not change the
device's real audio route or validate physical loudspeaker output.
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

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
LIBRARIES = ('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so')


def command(args, timeout=60):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stdout.decode('utf-8', errors='replace')[-4000:])
    return result.stdout


def digest(path):
    hasher = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            hasher.update(chunk)
    return hasher.hexdigest()


def binary(args, timeout=60):
    result = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode('utf-8', errors='replace')[-4000:])
    return result.stdout


def analyze_recording(path, mark_ms):
    probe = json.loads(command(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', path]))
    video = next(s for s in probe['streams'] if s['codec_type'] == 'video')
    audio = next(s for s in probe['streams'] if s['codec_type'] == 'audio')
    assert (video['width'], video['height']) == (320, 240) and audio['codec_name'] == 'aac'
    timing = json.loads(command(['ffprobe', '-v', 'error', '-select_streams', 'v', '-show_frames',
                                 '-show_entries', 'frame=best_effort_timestamp_time', '-of', 'json', path]))
    times = np.array([float(frame['best_effort_timestamp_time']) for frame in timing['frames']])
    assert len(times) > 30 and np.all(np.diff(times) > 0), 'recorded video must keep advancing'
    frames = np.frombuffer(binary(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:v:0',
                                   '-vsync', '0', '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-']),
                           np.uint8).reshape(-1, 240, 320, 3)
    pcm = np.frombuffer(binary(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:0',
                                '-ar', '48000', '-ac', '1', '-f', 'f32le', '-']), np.float32)
    assert len(frames) == len(times) and len(pcm) > 48000, 'both recorded streams are decodable'
    duration = float(probe['format']['duration'])
    mark = mark_ms / 1000
    assert abs(len(pcm) / 48000 - duration) < .12, 'recorded audio follows output duration'
    white = frames[:, 105:135, 145:175].mean(axis=(1, 2, 3)) > 225
    flashes = times[np.r_[False, white[1:] & ~white[:-1]]]
    offsets = []
    for t in flashes:
        if not (.35 < t < duration - .25 and abs(t - mark) > .3):
            continue
        begin, end = max(0, int((t-.16)*48000)), min(len(pcm), int((t+.16)*48000))
        energies = np.convolve(pcm[begin:end] ** 2, np.ones(240)/240, mode='valid')
        if len(energies) and energies.max() > 1e-9:
            active = np.flatnonzero(energies > energies.max() * .5)
            if len(active):
                offsets.append((float(t), (begin + int(active[0]))/48000 - float(t)))
    before = [offset for t, offset in offsets if t < mark - .3]
    after = [offset for t, offset in offsets if t > mark + .3]
    result = {'duration_seconds': duration, 'frames': len(frames), 'reconnect_seconds': mark,
              'audio_video_offsets_seconds': offsets, 'before': before, 'after': after,
              'sync_limit_seconds': .12, 'scope': 'decoded recording, not physical speaker or display'}
    passed = bool(before and after) and max(map(abs, before + after)) < .12
    result['result'] = 'PASS' if passed else 'FAIL'
    path.with_name('recording-analysis.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    assert passed, ('recording sync after route recovery', result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--fixture', type=Path, help='H.264/AAC MP4 long enough for both sessions')
    parser.add_argument('--record-fixture', type=Path, help='12 s flash-and-audio-pulse MP4')
    parser.add_argument('--manual', action='store_true', help='wait for a real device switch instead of injecting an error')
    parser.add_argument('--manual-pause', action='store_true', help='switch the real device while paused, then signal resume-confirmed')
    parser.add_argument('--manual-record', action='store_true', help='record while switching the real output device')
    parser.add_argument('--recording-only', action='store_true', help='run just the recording/recovery scenario')
    parser.add_argument('--trace-recording', action='store_true', help='capture diagnostic presentation timestamps')
    parser.add_argument('--direct-log', action='store_true', help='save SDK logs inside the isolated test process')
    args = parser.parse_args()
    out = ROOT / 'build/verification/audio-route' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    remote = '/data/local/tmp/playback-audio-route-' + out.name
    adb = ['adb', '-s', args.device]
    print('verification_directory=' + str(out), flush=True)
    result = {'artifact': str(args.artifact.resolve()), 'artifact_sha256': digest(args.artifact),
              'device': args.device, 'remote': remote}
    try:
        fixture = args.fixture or out / 'fixture.mp4'
        if not args.fixture:
            command(['ffmpeg', '-v', 'error', '-nostdin', '-f', 'lavfi', '-i', 'testsrc2=size=320x240:rate=30',
                     '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '150' if args.manual or args.manual_pause else '35',
                     '-c:v', 'libx264', '-preset', 'ultrafast', '-profile:v', 'main', '-level:v', '3.1',
                     '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '2', '-movflags', '+faststart', fixture], 120)
        result['fixture_sha256'] = digest(fixture)
        record_fixture = args.record_fixture or out / 'record-fixture.mp4'
        if not args.record_fixture:
            record_seconds = 100 if args.manual_record else 12
            pattern = (f'color=c=red:size=320x240:rate=30:duration={record_seconds},'
                       'drawbox=x=160:y=0:w=160:h=120:c=lime:t=fill,'
                       'drawbox=x=0:y=120:w=160:h=120:c=blue:t=fill,'
                       'drawbox=x=160:y=120:w=160:h=120:c=yellow:t=fill,'
                       'drawbox=x=128:y=96:w=64:h=48:c=white:t=fill:enable=lt(mod(t\\,1)\\,0.12)')
            audio = f'aevalsrc=0.2*sin(2*PI*440*t)*(0.2+0.8*lt(mod(t\\,1)\\,0.12)):s=48000:d={record_seconds}'
            command(['ffmpeg', '-v', 'error', '-nostdin', '-f', 'lavfi', '-i', pattern,
                     '-f', 'lavfi', '-i', audio, '-c:v', 'libx264', '-bf', '2', '-g', '30',
                     '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-shortest', record_fixture], 120)
        result['record_fixture_sha256'] = digest(record_fixture)
        android_jar = args.sdk / 'platforms/android-35/android.jar'
        classes = out / 'classes'
        classes.mkdir()
        sources = [ROOT / 'android/src/test/device/NativeStepSession.java',
                   ROOT / 'android/src/test/device/AudioRouteSession.java',
                   ROOT / 'android/src/test/device/PlaybackRecording.java',
                   *sorted((ROOT / '.upstream/java').rglob('*.java'))]
        command(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android_jar,
                 '-d', classes, *sources], 90)
        jar = out / 'route-test.jar'
        command([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', android_jar, '--output', jar,
                 *sorted(classes.rglob('*.class'))], 90)
        policy_test = out / 'libaudio_position_test.so'
        compiler = args.sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
        command([compiler, '-std=c++17', '-O1', '-shared', '-fPIC',
                 ROOT / 'android/src/test/cpp/audio_device_position_test.cpp', '-o', policy_test], 90)
        if args.direct_log:
            command([compiler, '-std=c++17', '-O1', '-shared', '-fPIC',
                     ROOT / 'android/src/test/cpp/device_test_logging.cpp', '-ldl',
                     '-o', out / 'libdevice_test_logging.so'], 90)
        command(adb + ['shell', 'mkdir', '-p', remote + '/ssl/certs'])
        command(adb + ['push', policy_test, remote + '/libaudio_position_test.so'])
        if args.direct_log:
            command(adb + ['push', out / 'libdevice_test_logging.so', remote + '/libdevice_test_logging.so'])
        result['native_sha256'] = {}
        with zipfile.ZipFile(args.artifact) as aar:
            for name in LIBRARIES:
                path = out / name
                path.write_bytes(aar.read('jni/arm64-v8a/' + name))
                command(adb + ['push', path, remote + '/' + name], 90)
                result['native_sha256'][name] = digest(path)
                actual = command(adb + ['shell', 'sha256sum', remote + '/' + name]).decode().split()[0]
                assert actual == result['native_sha256'][name], 'device library differs: ' + name
            cert = out / 'ca-certificates.crt'
            cert.write_bytes(aar.read('assets/ssl/certs/ca-certificates.crt'))
            command(adb + ['push', cert, remote + '/ssl/certs/ca-certificates.crt'])
        command(adb + ['push', jar, remote + '/route-test.jar'])
        command(adb + ['push', fixture, remote + '/fixture.mp4'], 90)
        actual = command(adb + ['shell', 'sha256sum', remote + '/fixture.mp4'], 90).decode().split()[0]
        assert actual == result['fixture_sha256'], 'device fixture differs'
        command(adb + ['push', record_fixture, remote + '/record-fixture.mp4'], 90)
        actual = command(adb + ['shell', 'sha256sum', remote + '/record-fixture.mp4'], 90).decode().split()[0]
        assert actual == result['record_fixture_sha256'], 'device recording fixture differs'
        command(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'])
        cmd = adb + ['shell', 'timeout', '-s', 'KILL', '150' if args.manual or args.manual_pause or args.manual_record else '65', 'env',
                     'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/route-test.jar']
        if args.trace_recording:
            cmd.append('PLAYBACK_TEST_PRESENTATION_TRACE=1')
        if args.direct_log:
            cmd.extend(['PLAYBACK_TEST_LOG_FILE=' + remote + '/native-direct.log', 'PLAYBACK_TEST_ERROR_DETAILS=1'])
        cmd += ['app_process', '/system/bin', 'com.ai.playback.internal.AudioRouteSession',
                remote, remote + '/fixture.mp4', remote + '/record-fixture.mp4']
        if args.manual:
            cmd.append('manual')
        elif args.manual_pause:
            cmd.append('manual-pause')
        elif args.manual_record:
            cmd.append('manual-record')
        elif args.recording_only:
            cmd.append('recording')
        with (out / 'filtered-logcat.log').open('wb') as capture:
            logcat = subprocess.Popen(adb + ['logcat', '-v', 'threadtime', '-T', '1', '-s',
                                             'PlaybackAudio:I', 'PlaybackError:E', 'PlaybackSync:I',
                                             'PlaybackRecord:I', 'AudioStreamLegacy:D'],
                                      stdout=capture, stderr=subprocess.STDOUT)
            try:
                if args.manual or args.manual_pause or args.manual_record:
                    process = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                               text=True, encoding='utf-8', errors='replace')
                    lines = []
                    for line in process.stdout:
                        lines.append(line)
                        print(line.rstrip(), flush=True)
                    returncode = process.wait(timeout=10)
                    output = ''.join(lines).encode('utf-8')
                else:
                    completed = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=75)
                    returncode, output = completed.returncode, completed.stdout
            finally:
                logcat.terminate()
                try:
                    logcat.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    logcat.kill()
                    logcat.wait()
        if args.direct_log:
            command(adb + ['pull', remote + '/native-direct.log', out / 'native-direct.log'], 30)
        text = output.decode('utf-8', errors='replace')
        (out / 'device.log').write_text(text, encoding='utf-8')
        print('\n'.join(line for line in text.splitlines() if not line.startswith('TEST_AUDIO_TIME ')), flush=True)
        result['returncode'] = returncode
        match = re.search(r'AUDIO_ROUTE_PID (\d+)', text)
        result['pid'] = int(match[1]) if match else None
        assert 'PASS audio_position_policy' in text, 'device position policy failed'
        scenarios = (('manual_route_reconnect',) if args.manual else
                     ('manual_paused_route_reconnect',) if args.manual_pause else
                     ('manual_recording_reconnect',) if args.manual_record else
                     ('recording_reconnect',) if args.recording_only else
                     ('playing_reconnect', 'paused_reconnect', 'rate_reconnect', 'other_audio_errors_remain_terminal',
                      'paused_disconnect_then_stop', 'repeated_disconnect_recovers', 'unstable_recovery_is_bounded',
                      'network_reconnect', 'recording_reconnect'))
        for name in scenarios:
            assert 'PASS ' + name in text, 'missing scenario: ' + name
        assert returncode == 0, 'test process failed; see device.log'
        if not args.manual and not args.manual_pause:
            mark = re.search(r'RECORD_RECONNECT_MS (\d+)', text)
            assert mark, 'recording reconnect timestamp missing'
            command(adb + ['pull', remote + '/audio-route-record.mp4', out / 'audio-route-record.mp4'], 90)
            result['recording'] = analyze_recording(out / 'audio-route-record.mp4', int(mark[1]))
        result['result'] = 'PASS'
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
