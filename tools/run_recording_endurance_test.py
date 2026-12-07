"""Production-AAR recording endurance; real seconds, generated media, bounded analysis.

--headless uses an independent shell ART process without installing an APK. Visible mode installs
only its test host. Wake keys every 10 seconds change no persistent settings. Requires SDK 35.
"""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import subprocess
import time
import uuid
import zipfile

import numpy as np
from run_frame_capture_test import run, digest

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'com.ai.playback.recordendurance'


def fixture(path):
    subtitle = path.parent / 'source.srt'
    subtitle.write_text(''.join(f'{i+1}\n00:00:{i*2:02d},000 --> 00:00:{i*2+1:02d},500\n'
                                f'Actual subtitle {i+1}\n\n' for i in range(6)), encoding='utf-8')
    pattern = ('color=c=red:size=1280x720:rate=30:duration=12,'
               'drawbox=x=640:y=0:w=640:h=360:c=lime:t=fill,'
               'drawbox=x=0:y=360:w=640:h=360:c=blue:t=fill,'
               'drawbox=x=640:y=360:w=640:h=360:c=yellow:t=fill,'
               'drawbox=x=512:y=288:w=256:h=144:c=white:t=fill:enable=lt(mod(t\\,1)\\,0.12),'
               "drawtext=fontfile='C\\:/Windows/Fonts/consola.ttf':text='SOURCE %{pts}':x=80:y=580:fontsize=42:fontcolor=white")
    run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', pattern,
         '-f', 'lavfi', '-i', 'aevalsrc=0.2*sin(2*PI*440*t)*(0.2+0.8*lt(mod(t\\,1)\\,0.12)):s=48000:d=12',
         '-f', 'lavfi', '-i', 'aevalsrc=0.2*sin(2*PI*880*t)*(0.2+0.8*lt(mod(t\\,1)\\,0.12)):s=48000:d=12',
         '-i', subtitle, '-map', '0:v', '-map', '1:a', '-map', '2:a', '-map', '3:s',
         '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '20', '-bf', '2', '-g', '30',
         '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-c:s', 'mov_text', '-t', '12', path])


def build(args, out):
    sdk = args.sdk; bt = sdk / 'build-tools/35.0.0'; android = sdk / 'platforms/android-35/android.jar'
    ndk = sdk / 'ndk/29.0.14206865'
    failure_source = ROOT / 'android/src/test/cpp/recording_failure_test.cpp'
    position_source = ROOT / 'android/src/test/cpp/audio_device_position_test.cpp'
    run([ndk / 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd',
         '-std=c++17', '-O1', '-shared', '-fPIC', failure_source, position_source,
         '-lmediandk', '-landroid', '-o', out / 'librecording_test.so'])
    with zipfile.ZipFile(args.artifact) as aar:
        (out / 'sdk.jar').write_bytes(aar.read('classes.jar'))
        libraries = ['libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so']
        for name in libraries:
            (out / name).write_bytes(aar.read('jni/arm64-v8a/' + name))
        assets = {name: aar.read(name) for name in aar.namelist()
                  if name.startswith('assets/') and not name.endswith('/')}
    cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'caches/modules-2/files-2.1'
    deps = [next((cache / group / name / version).glob('*/' + name + '-' + version + '.jar'))
            for group, name, version in [('org.jetbrains.kotlin', 'kotlin-stdlib', '2.3.10'),
                                        ('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.7.3'),
                                        ('org.jetbrains.kotlinx', 'kotlinx-coroutines-android', '1.7.3')]]
    classes = out / 'classes'; classes.mkdir()
    sources = [ROOT / 'android/src/test/device' / name for name in
               ['OutputRecordingShell.java', 'RecordingEnduranceShell.java', 'RecordingEnduranceActivity.java', 'PlaybackResourceProbe.java', 'RecordingResourceProbe.java']]
    run(['javac', '-encoding', 'UTF-8', '--release', '17', '-cp',
         os.pathsep.join(map(str, [android, out / 'sdk.jar', *deps])), '-d', classes, *sources])
    run([bt / 'd8.bat', '--min-api', '26', '--lib', android, '--output', out / 'test.jar',
         out / 'sdk.jar', *deps, *classes.rglob('*.class')])
    manifest = out / 'AndroidManifest.xml'
    manifest.write_text(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{PACKAGE}">
      <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
      <application android:debuggable="true" android:extractNativeLibs="true" android:label="Recording Endurance Test">
        <activity android:name="com.ai.playback.recordtest.RecordingEnduranceActivity" android:exported="true" android:screenOrientation="portrait">
          <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
        </activity></application></manifest>''', encoding='utf-8')
    unsigned, signed = out / 'unsigned.apk', out / 'endurance-test.apk'
    run([bt / 'aapt2.exe', 'link', '-I', android, '--manifest', manifest, '-o', unsigned])
    with zipfile.ZipFile(unsigned, 'a') as apk, zipfile.ZipFile(out / 'test.jar') as dex:
        apk.writestr('classes.dex', dex.read('classes.dex'))
        apk.write(out / 'source.mp4', 'assets/source.mp4')
        for name in [*libraries, 'librecording_test.so']: apk.write(out / name, 'lib/arm64-v8a/' + name)
        for name, data in assets.items(): apk.writestr(name, data)
    run([bt / 'apksigner.bat', 'sign', '--ks', Path.home() / '.android/debug.keystore',
         '--ks-pass', 'pass:android', '--out', signed, unsigned])
    policy_headers = [ROOT / 'android/src/main/cpp' / name for name in
                      ['audio_device_position.h', 'audio_recording_timeline.h']]
    return signed, {str(path.relative_to(ROOT)): digest(path) for path in
                    [*sources, failure_source, position_source, *policy_headers]}


def binary(command, timeout=40):
    return subprocess.run(list(map(str, command)), check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout).stdout


@contextmanager
def diagnostic_trace(adb, path):
    # Stream selected SDK tags so a noisy system codec cannot overwrite a short failure
    # between the ten-second resource polls. This changes no device logging properties.
    with path.open('wb') as output:
        process = subprocess.Popen(adb + ['logcat', '-v', 'threadtime', '-s',
            'PlaybackRecord:I', 'PlaybackError:E', 'PlaybackVideo:I', 'PlaybackAudio:I', 'PlaybackSync:I'],
            stdout=output, stderr=subprocess.STDOUT)
        try: yield
        finally:
            process.terminate()
            try: process.wait(timeout=10)
            except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=10)


def headless(args, out, adb):
    """No installation or business UI; finite remote ART process owns all codec resources."""
    remote = '/data/local/tmp/playback-endurance-' + uuid.uuid4().hex[:12]
    run(adb + ['shell', 'mkdir', '-p', remote])
    for name in ['test.jar', 'source.mp4', 'libc++_shared.so', 'libgstreamer_android.so',
                 'libplayback_native.so', 'librecording_test.so']:
        run(adb + ['push', out / name, remote + '/' + name])
    diagnostic_env = ['PLAYBACK_TEST_AUDIO_TIMELINE=1'] if args.audio_timeline else []
    command = adb + ['shell', 'env', *diagnostic_env, 'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/test.jar',
                     'PLAYBACK_TEST_ERROR_DETAILS=1', 'app_process', '/system/bin',
                     'com.ai.playback.recordtest.RecordingEnduranceShell', remote, str(args.seconds)]
    if args.lifecycle_only: command.append('lifecycle')
    if args.codec_only: command.append('codecs')
    if args.playback_only: command.append('playback')
    (out / 'command.json').write_text(json.dumps(command, indent=2), encoding='utf-8')
    run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
    with (out / 'device.log').open('wb') as log, diagnostic_trace(adb, out / 'native-trace.log'):
        process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
        started = time.monotonic()
        deadline = started + args.seconds + 180
        execution = {'remote': remote, 'command': command, 'started_utc_epoch_s': time.time()}
        try:
            while process.poll() is None:
                if time.monotonic() >= deadline: raise RuntimeError('headless endurance deadline exceeded')
                text = (out / 'device.log').read_text(encoding='utf-8', errors='replace')
                resources = [line for line in text.splitlines() if line.startswith('RESOURCE ')]
                if resources: print(resources[-1], flush=True)
                power = run(adb + ['shell', 'dumpsys', 'power'])
                awake = re.search(r'mWakefulness=(\w+)', power)
                with (out / 'power.jsonl').open('a', encoding='utf-8') as states:
                    states.write(json.dumps({'wall_time': time.time(), 'wakefulness': awake[1] if awake else 'unknown'}) + '\n')
                run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
                time.sleep(10)
            text = (out / 'device.log').read_text(encoding='utf-8', errors='replace')
            if 'ENDURANCE_RESULT ' in text: run(adb + ['pull', remote + '/endurance.mp4', out / 'endurance.mp4'], timeout=180)
            expected = 'PASS: resource/lifecycle smoke only' if args.lifecycle_only else 'PASS: real elapsed endurance'
            if args.codec_only: expected = 'PASS: platform codec probe completed'
            if args.playback_only: expected = 'PASS: playback resource counterpart completed'
            assert process.returncode == 0 and expected in text, (
                f'headless endurance failed: remote exit={process.returncode}; see {out}')
            return remote
        except BaseException as failure:
            execution['host_error'] = repr(failure)
            raise
        finally:
            text = (out / 'device.log').read_text(encoding='utf-8', errors='replace')
            pid = re.search(r'^ENDURANCE_PID (\d+)', text, re.M)
            resources = re.findall(r'^RESOURCE recording (\d+) .* (\d+)$', text, re.M)
            execution.update({'remote_exit_before_cleanup': process.poll(),
                              'elapsed_s': round(time.monotonic() - started, 3),
                              'device_pid': int(pid[1]) if pid else None,
                              'last_progress': {'elapsed_ms': int(resources[-1][0]), 'frames': int(resources[-1][1])}
                                               if resources else None,
                              'recording_completed': 'ENDURANCE_RESULT ' in text})
            try:
                if process.poll() is None and pid:
                    # Both the class and unique directory must still belong to this run.
                    identity = binary(adb + ['exec-out', 'cat', '/proc/' + pid[1] + '/cmdline'], timeout=10)
                    if remote.encode() in identity and b'com.ai.playback.recordtest.RecordingEnduranceShell' in identity:
                        run(adb + ['shell', 'kill', '-TERM', pid[1]], timeout=10)
                        execution['owned_remote_terminated'] = True
            except Exception as failure:
                execution['cleanup_error'] = repr(failure)
            finally:
                # Even failed remote cleanup must release the host client and trace context.
                if process.poll() is None:
                    process.terminate()
                    try: process.wait(timeout=10)
                    except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=10)
                execution['host_client_exit_after_cleanup'] = process.returncode
                (out / 'execution.json').write_text(json.dumps(execution, indent=2), encoding='utf-8')


def verify(out, seconds):
    path = out / 'endurance.mp4'
    probe = json.loads(run(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', path]))
    (out / 'probe.json').write_text(json.dumps(probe, indent=2), encoding='utf-8')
    video = next(s for s in probe['streams'] if s['codec_type'] == 'video')
    assert (video['width'], video['height'], video['codec_name']) == (1280, 720, 'h264')
    assert abs(float(probe['format']['duration']) - seconds) < 1
    metadata = json.loads(run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_frames',
                              '-show_entries', 'frame=best_effort_timestamp_time', '-of', 'json', path], timeout=180))
    times = np.array([float(frame['best_effort_timestamp_time']) for frame in metadata['frames']])
    assert abs(times[0]) < .002 and np.all(np.diff(times) > 0), 'strictly monotonic output video PTS'
    assert np.max(np.diff(times)) < .5, ('output frame stall', np.max(np.diff(times)))
    text = (out / 'device.log').read_text(encoding='utf-8')
    actions = [(int(ms) / 1000, name) for ms, name in re.findall(r'^ACTION (\d+) (\w+)', text, re.M)]
    pauses = []
    for index, (t, name) in enumerate(actions):
        if name == 'pause': pauses.append((t + .6, next(end for end, action in actions[index+1:] if action == 'resume') - .3))
    pause_index, paused_frame, pause_difference = 0, None, 0.0
    # Analyze all output frames, but retain only small metrics; never keep a 30-minute RGB array.
    command = ['ffmpeg', '-v', 'error', '-i', str(path), '-an', '-vf', 'scale=160:90',
               '-fps_mode', 'passthrough', '-enc_time_base', '1:1000000',
               '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-']
    colors, white, overlays = [], [], []
    with (out / 'decode-errors.log').open('wb') as errors:
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=errors)
        try:
            while True:
                data = process.stdout.read(160 * 90 * 3)
                if not data: break
                assert len(data) == 160 * 90 * 3, 'complete decoded frame'
                pixels = np.frombuffer(data, np.uint8).reshape(90, 160, 3)
                t = times[len(colors)]
                while pause_index < len(pauses) and t >= pauses[pause_index][1]:
                    pause_index += 1; paused_frame = None
                if pause_index < len(pauses) and pauses[pause_index][0] <= t < pauses[pause_index][1]:
                    if paused_frame is None: paused_frame = pixels.astype(np.int16)
                    pause_difference = max(pause_difference, float(np.abs(pixels.astype(np.int16) - paused_frame).mean()))
                colors.append(pixels[12:24, 12:24].mean(axis=(0, 1)))
                white.append(pixels[41:49, 74:86].mean() > 225)
                overlays.append(pixels[83:85, 3:5].mean(axis=(0, 1)))
            assert process.wait(timeout=30) == 0, 'complete file must decode without error'
        finally:
            if process.poll() is None: process.kill(); process.wait(timeout=10)
            process.stdout.close()
    assert (out / 'decode-errors.log').stat().st_size == 0, 'no decoder errors'
    colors, white, overlays = np.array(colors), np.array(white), np.array(overlays)
    assert len(times) == len(colors)
    assert colors.max(axis=1).min() > 15, 'no wholly black sampled output frame'
    assert pause_index == len(pauses) and pause_difference < 2, 'paused output must retain actual picture'
    cyan = (overlays[:, 0] < 15) & (overlays[:, 1] > 200) & (overlays[:, 2] > 200)
    assert cyan.sum() > 30 and (~cyan).sum() > 30, 'actual subtitle overlay appears and clears'
    resources = [{'stage': stage, 'elapsed_ms': int(elapsed), 'fd': int(fd), 'threads': int(threads),
                  'native_heap': int(heap), 'rss': int(rss), 'frames': int(frames)}
                 for stage, elapsed, fd, threads, heap, rss, frames in
                 re.findall(r'^RESOURCE (\S+) (\d+) (\d+) (\d+) (\d+) (-?\d+) (\d+)', text, re.M)]
    (out / 'resources.json').write_text(json.dumps(resources, indent=2), encoding='utf-8')
    cycles = max(1, seconds // 60)
    checked = []
    failures = []
    for cycle in sorted({0, cycles // 2, cycles - 1}):
        marks = {name: t for t, name in actions if cycle * 60 <= t < (cycle + 1) * 60}
        assert len(marks) == 10, ('all combination actions executed', cycle, marks)
        def select(begin, end): return (times >= begin) & (times < end)
        original = colors[select(cycle * 60 + 2, marks['gray'] - .3)]
        gray = colors[select(marks['gray'] + .4, marks['rate2'] - .3)]
        assert len(original) > 30 and (original[:, 0] - original[:, 1]).min() > 100
        assert len(gray) > 30 and np.ptp(gray, axis=1).max() < 4
        flashes = times[np.r_[False, white[1:] & ~white[:-1]]]
        slow = np.diff(flashes[(flashes > cycle * 60 + 2) & (flashes < marks['gray'] - .2)])
        fast = np.diff(flashes[(flashes > marks['rate2'] + .5) & (flashes < marks['mute'] - .2)])
        assert len(slow) > 2 and abs(np.median(slow) - 1) < .15
        assert len(fast) > 4 and abs(np.median(fast) - .5) < .1
        def pcm(begin, end):
            return np.frombuffer(binary(['ffmpeg', '-v', 'error', '-ss', str(begin), '-i', path,
                '-t', str(end - begin), '-vn', '-ar', '8000', '-ac', '1', '-f', 'f32le', '-']), np.float32)
        quiet = pcm(marks['mute'] + 1, marks['sound'] - .3)
        paused = pcm(marks['pause'] + .6, marks['resume'] - .3)
        assert len(quiet) > 4000 and np.sqrt(np.mean(quiet**2)) < .0003, 'actual recorded mute'
        assert len(paused) > 4000 and np.sqrt(np.mean(paused**2)) < .0003, 'actual recorded pause'
        first = pcm(cycle * 60 + 2, marks['gray'] - .3)
        other = pcm(marks['track1'] + 1, marks['half'] - .3)
        reduced = pcm(marks['half'] + 1, marks['color'] - .3)
        volume_ratio = float(np.quantile(np.abs(reduced), .75) / np.quantile(np.abs(other), .75))
        assert .4 < volume_ratio < .6, ('actual half-volume output', volume_ratio)
        def dominant(samples):
            spectrum = np.abs(np.fft.rfft(samples * np.hanning(len(samples))))
            return np.fft.rfftfreq(len(samples), 1 / 8000)[np.argmax(spectrum)]
        first_hz, other_hz = float(dominant(first)), float(dominant(other))
        if not (abs(first_hz - 440) < 5 and abs(other_hz - 880) < 5):
            failures.append(f'actual audio track output: cycle={cycle}, first={first_hz}, other={other_hz}')
        offsets = []
        begin, end = cycle * 60 + 2, marks['gray'] - .3
        for t in flashes[(flashes > begin + .2) & (flashes < end - .2)]:
            position = int((t - begin) * 8000)
            a, b = max(0, position - 1280), min(len(first), position + 1280)
            energies = np.convolve(first[a:b]**2, np.ones(40) / 40, mode='valid')
            active = np.flatnonzero(energies > energies.max() * .5)
            assert len(active), 'source pulse remains audible'
            offsets.append((a + int(active[0])) / 8000 + begin - t)
        assert offsets and max(abs(t) for t in offsets) < .12, ('recorded A/V pulse drift', offsets)
        checked.append({'cycle': cycle, 'av_pulse_offsets_s': offsets,
                        'period_1x_s': float(np.median(slow)), 'period_2x_s': float(np.median(fast)),
                        'tone_0_hz': first_hz, 'tone_1_hz': other_hz,
                        'half_volume_ratio': volume_ratio})
    # Preserve independent media findings even if the later resource assertion fails.
    # This is not an overall PASS; the original resource budgets/assertions remain below.
    (out / 'media-analysis.json').write_text(json.dumps({
        'duration_s': float(probe['format']['duration']), 'video_frames': len(times),
        'max_video_gap_s': float(np.diff(times).max()), 'checked_cycles': checked,
        'paused_picture_mean_difference_max': pause_difference,
        'subtitle_overlay_frames': int(cyan.sum()), 'failures': list(failures),
        'status': 'FAIL' if failures else 'PASS', 'scope': 'media assertions only'}, indent=2), encoding='utf-8')
    active = [sample for sample in resources if sample['stage'] == 'recording' and sample['elapsed_ms'] >= 30000]
    assert active, 'resource samples after warmup'
    # The first combination cycle deliberately initializes extra audio/GL pools. Compare
    # complete operation cycles after warmup, rather than unlike phases of that first cycle.
    # Repeated-admission fd/thread comparisons use matching paused/cache boundaries on device.
    steady = [s for s in active if s['elapsed_ms'] >= 120000]
    growth = {}
    if seconds >= 600:
        assert len(steady) >= 36, 'enough complete-cycle resource observations'
        for field in ('fd', 'threads', 'native_heap', 'rss'):
            # Whole and A-B modes alternate each minute, so the full operation period is
            # two minutes. Four-minute windows weight both modes equally (old 3 min did not).
            first = [s[field] for s in steady if 120000 <= s['elapsed_ms'] < 360000]
            last_pair_end = (seconds // 120) * 120000
            last = [s[field] for s in steady if last_pair_end - 240000 <= s['elapsed_ms'] < last_pair_end]
            assert len(first) >= 22 and len(last) >= 22, 'complete paired-mode resource windows'
            before = float(np.median(first))
            after = float(np.median(last))
            growth[field] = {'first_four_minutes_median': before, 'last_four_minutes_median': after,
                             'change': after - before}
        (out / 'resource-analysis.json').write_text(json.dumps({
            'growth': growth, 'fd_growth_budget': 2, 'thread_growth_budget': 2,
            'scope': 'active recording resource windows; original assertions follow'}, indent=2), encoding='utf-8')
        if growth['fd']['change'] > 2:
            failures.append('recording descriptors accumulate across complete cycles: ' + str(growth['fd']['change']))
        if growth['threads']['change'] > 2:
            failures.append('recording threads accumulate across complete cycles: ' + str(growth['threads']['change']))
    # Keep every original limit. Independent findings survive an unrelated failure;
    # collecting them must still make this run fail, including --analyze invocations.
    assert not failures, '; '.join(failures)
    return {'duration_s': float(probe['format']['duration']), 'video_frames': len(times),
            'max_video_gap_s': float(np.diff(times).max()), 'checked_cycles': checked,
            'resource_samples': len(resources), 'fd_range': [min(s['fd'] for s in active), max(s['fd'] for s in active)],
            'threads_range': [min(s['threads'] for s in active), max(s['threads'] for s in active)],
            'native_heap_first_last': [active[0]['native_heap'], active[-1]['native_heap']],
            'rss_first_last': [active[0]['rss'], active[-1]['rss']], 'complete_cycle_resource_growth': growth,
            'paused_picture_mean_difference_max': pause_difference, 'subtitle_overlay_frames': int(cyan.sum())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True); parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--seconds', type=int, default=1800)
    parser.add_argument('--build-only', action='store_true', help='Build the isolated test APK without accessing a device')
    parser.add_argument('--headless', action='store_true', help='Use shell ART and a test-only GPU sink; no installation or visible video')
    parser.add_argument('--lifecycle-only', action='store_true', help='Headless short lifecycle diagnostic; no endurance-duration PASS')
    parser.add_argument('--codec-only', action='store_true', help='Headless minimal platform codec counterpart; not a recording acceptance run')
    parser.add_argument('--playback-only', action='store_true', help='Same control schedule without recording; resource diagnostic only')
    parser.add_argument('--audio-timeline', action='store_true', help='Headless opt-in one-second PCM timing diagnostics; no PCM capture')
    parser.add_argument('--analyze', type=Path, help='Analyze a completed run without touching the device')
    args = parser.parse_args()
    if not 60 <= args.seconds <= 1800: parser.error('--seconds must be 60..1800')
    if args.lifecycle_only and not args.headless: parser.error('--lifecycle-only requires --headless')
    if args.codec_only and (not args.headless or args.lifecycle_only): parser.error('--codec-only requires headless without lifecycle-only')
    if args.playback_only and (not args.headless or args.codec_only or args.lifecycle_only):
        parser.error('--playback-only requires headless without other diagnostic modes')
    if args.audio_timeline and not args.headless: parser.error('--audio-timeline requires --headless')
    if args.analyze:
        result = verify(args.analyze, args.seconds)
        (args.analyze / 'analysis.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print(json.dumps(result, indent=2), flush=True); return
    out = ROOT / 'build/verification/recording-endurance' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True); print('EVIDENCE=' + str(out), flush=True)
    result = {'device': args.device, 'seconds': args.seconds, 'artifact': str(args.artifact),
              'artifact_sha256': digest(args.artifact), 'status': 'SETUP'}
    def save(): (out / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    save(); adb = ['adb', '-s', args.device]; started = False
    try:
        fixture(out / 'source.mp4'); apk, sources = build(args, out)
        # Keep the exact host/native inputs with the jar and AAR hashes. Later edits
        # must not be mistaken for the code used by a long-running, already loaded test.
        snapshot = out / 'host-source-snapshot'
        names = [*sources, 'tools/run_recording_endurance_test.py', 'tools/run_frame_capture_test.py',
                 'android/src/main/cpp/aaudio_sink.cpp', 'android/src/main/cpp/output_recording.cpp',
                 'android/src/main/cpp/playback_native.cpp', 'android/src/main/cpp/Android.mk',
                 'android/src/main/cpp/amc_video_decoder.c',
                 'third_party/gstreamer/subprojects/gst-plugins-bad/sys/androidmedia/gstamcvideodec.c']
        snapshot_hashes = {}
        for name in names:
            source = ROOT / name
            if name in sources: assert digest(source) == sources[name], 'test source changed during compilation: ' + name
            target = snapshot / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(source.read_bytes())
            snapshot_hashes[name] = digest(target)
        (out / 'host-source-snapshot.json').write_text(json.dumps(snapshot_hashes, indent=2), encoding='utf-8')
        result.update({'native_sha256': digest(out / 'libplayback_native.so'), 'apk_sha256': digest(apk),
                       'source_sha256': digest(out / 'source.mp4'), 'test_sources': sources, 'status': 'RUNNING'})
        save()
        if args.build_only:
            result['status'] = 'BUILT_NOT_RUN'; save()
            print('Built isolated endurance test APK: ' + str(apk), flush=True); return
        if args.headless:
            result['mode'] = 'shell_art'; save()
            result['remote'] = headless(args, out, adb)
            if args.lifecycle_only or args.codec_only or args.playback_only:
                result['status'] = 'DIAGNOSTIC_COMPLETED' if args.codec_only or args.playback_only else 'PASS_LIFECYCLE_ONLY'; save()
                print('Completed selected diagnostic only; no endurance run; evidence=' + str(out), flush=True); return
            result.update(verify(out, args.seconds)); result['status'] = 'PASS'; save()
            print('PASS: real-time recording endurance and independent analysis; evidence=' + str(out), flush=True)
            return
        (out / 'install.log').write_text(run(adb + ['install', '--no-incremental', '-r', apk], timeout=90), encoding='utf-8')
        run(adb + ['shell', 'am', 'force-stop', PACKAGE])
        run(adb + ['shell', 'run-as', PACKAGE, 'mkdir', '-p', 'files'])
        run(adb + ['shell', 'run-as', PACKAGE, 'sh', '-c',
                   "'echo RUNNING > files/endurance.status; : > files/endurance.log'"])
        run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
        started = True
        (out / 'launch.log').write_text(run(adb + ['shell', 'am', 'start', '-W', '-n',
            PACKAGE + '/com.ai.playback.recordtest.RecordingEnduranceActivity', '--ei', 'seconds', args.seconds]), encoding='utf-8')
        deadline = time.monotonic() + args.seconds + 180
        diagnostic_lines = set()
        while time.monotonic() < deadline:
            status = binary(adb + ['exec-out', 'run-as', PACKAGE, 'cat', 'files/endurance.status']).strip()
            device_log = binary(adb + ['exec-out', 'run-as', PACKAGE, 'cat', 'files/endurance.log']).decode('utf-8', errors='replace')
            (out / 'device.log').write_text(device_log, encoding='utf-8')
            diagnostics = binary(adb + ['logcat', '-d', '-v', 'threadtime', '-s',
                'PlaybackRecord:I', 'PlaybackError:E', 'PlaybackVideo:I', 'PlaybackAudio:I', 'PlaybackSync:I'])
            with (out / 'native-trace.log').open('ab') as trace:
                for line in diagnostics.splitlines(keepends=True):
                    if line not in diagnostic_lines:
                        diagnostic_lines.add(line); trace.write(line)
            resources = [line for line in device_log.splitlines() if line.startswith('RESOURCE ')]
            if resources: print(resources[-1], flush=True)
            power = run(adb + ['shell', 'dumpsys', 'power'])
            awake = re.search(r'mWakefulness=(\w+)', power)
            with (out / 'power.jsonl').open('a', encoding='utf-8') as log:
                log.write(json.dumps({'wall_time': time.time(), 'wakefulness': awake[1] if awake else 'unknown'}) + '\n')
            if status in (b'PASS', b'FAIL'): break
            run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
            time.sleep(10)
        else: raise RuntimeError('real-time endurance deadline exceeded')
        result['device_status'] = status.decode('ascii', errors='replace'); save()
        # Preserve the finished primary movie even when a later lifecycle assertion fails.
        if 'ENDURANCE_RESULT ' in device_log:
            folder = binary(adb + ['exec-out', 'run-as', PACKAGE, 'cat', 'files/endurance.path']).decode().strip()
            assert re.fullmatch(r'endurance_[0-9a-f]+', folder), 'owned test folder'
            with (out / 'endurance.mp4').open('wb') as stream:
                subprocess.run(adb + ['exec-out', 'run-as', PACKAGE, 'cat', 'files/' + folder + '/endurance.mp4'],
                               stdout=stream, stderr=subprocess.PIPE, check=True, timeout=180)
        assert status == b'PASS', 'device endurance failed; see ' + str(out / 'device.log')
        result.update(verify(out, args.seconds)); result['status'] = 'PASS'; save()
        print('PASS: recording endurance, output analysis and lifecycle; evidence=' + str(out), flush=True)
    except BaseException as failure:
        result['status'] = 'FAIL'; result['error'] = repr(failure); save(); raise
    finally:
        # Terminate only this independently installed test; its Activity releases the wake flag.
        if started: run(adb + ['shell', 'am', 'force-stop', PACKAGE])


if __name__ == '__main__': main()
