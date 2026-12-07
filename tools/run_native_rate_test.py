"""Explicit rate/whole-video/A-B integration test. Requires debug AAR, NDK r29, ffmpeg and adb.

Compiles a silent native test against the actual AAR libraries. By default it installs
an isolated test APK; --headless instead uses shell ART with no Activity/installation.
It does not drive the user's app or play through the speaker. Artifacts stay under
build/. The default APK route may require device unlock/install confirmation.
"""
import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid
import zipfile
from decimal import Decimal

ROOT = Path(__file__).resolve().parents[1]


def native_java_sources():
    # These JNI tests declare their own NativeSession ABI stub. Recording hosts use the
    # actual AAR/Kotlin API and must be compiled separately, never by a directory wildcard.
    return [ROOT / 'android/src/test/device' / name for name in (
        'NativeRateTest.java', 'NativeRateShell.java', 'NativeStepSession.java',
        'NativeScrubSession.java', 'NativeAudioSession.java', 'NativeSubtitleSession.java',
        'NativeCompatibilitySession.java', 'NativeResourceProbe.java',
        'NativeRateTestActivity.java', 'NativeRateInstrumentation.java')]


def run(args, **kwargs):
    print(' '.join(map(str, args)), flush=True)
    result = subprocess.run(list(map(str, args)), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kwargs)
    print(result.stdout.decode('utf-8', errors='replace'), flush=True)
    result.check_returncode()
    return result


def power_state(adb):
    result = subprocess.run(adb + ['shell', 'dumpsys', 'power'], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=10, check=True)
    match = re.search(rb'^\s*mWakefulness=(\w+)', result.stdout, re.M)
    return match.group(1).decode('ascii') if match else 'unknown'


def run_headless_session(adb, command, subtitle_log=None):
    if subtitle_log is None:
        return subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=240)
    # Codec/vendor traffic can overwrite the device ring buffer before a whole
    # subtitle scenario finishes. Stream boundary records while the test runs;
    # filter the test PID afterwards instead of relying on a late logcat dump.
    with subtitle_log.open('wb') as capture:
        logcat = subprocess.Popen(adb + ['logcat', '-b', 'all', '-v', 'threadtime',
            '-T', '1', '-s', 'PlaybackSubtitles:V'], stdout=capture, stderr=subprocess.STDOUT)
        try:
            return subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=240)
        finally:
            logcat.terminate()
            try:
                logcat.wait(timeout=5)
            except subprocess.TimeoutExpired:
                logcat.kill()
                logcat.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device')
    parser.add_argument('--artifact', type=Path, help='AAR or APK whose actual native libraries are verified; defaults to debug AAR')
    parser.add_argument('--ndk', type=Path, required=True)
    parser.add_argument('--build-only', action='store_true', help='build test APK without touching a device')
    parser.add_argument('--loops-only', action='store_true', help='run whole-video/A-B tests independently of the existing rate stress test')
    parser.add_argument('--headless', action='store_true', help='run silent local-file tests in shell ART without installing or opening an Activity')
    parser.add_argument('--steps-only', action='store_true', help='run decoded-frame tests (requires --headless)')
    parser.add_argument('--sdk-steps-only', action='store_true', help='test actual JNI hardware/GPU frame steps in shell ART')
    parser.add_argument('--scrub-only', action='store_true', help='test actual playbin scrub seeks with silent capture output')
    parser.add_argument('--sdk-scrub-only', action='store_true', help='test production JNI hardware/GPU scrubbing in shell ART')
    parser.add_argument('--loop-probe', action='store_true', help='same-input loop diagnostic; requires --sdk-scrub-only')
    parser.add_argument('--audio-only', action='store_true', help='test multi-track selection and actual PCM with silent capture output')
    parser.add_argument('--cutover-only', action='store_true', help='run isolated audio cutover/seek concurrency checks')
    parser.add_argument('--amc-audio-only', action='store_true', help='verify actual MediaCodec AAC selection/PCM and decoder-to-track identities with silent output')
    parser.add_argument('--amc-whole-only', action='store_true', help='focus the existing MediaCodec whole-loop/rate/track case; requires --amc-audio-only')
    parser.add_argument('--rate-transitions-only', action='store_true', help='capture complete rate-change PCM including the initial transient; requires --headless')
    parser.add_argument('--event-trace', action='store_true', help='observe actual event returns in the isolated MediaCodec test; requires --amc-audio-only')
    parser.add_argument('--sdk-audio-only', action='store_true', help='test source-scoped production JNI/hardware/GPU audio selection')
    parser.add_argument('--sdk-subtitles-only', action='store_true', help='test embedded text subtitles against production JNI/hardware/GPU')
    parser.add_argument('--short-subtitle-fixture', type=Path, help='run only the supplied 600s MP4 with two 40s subtitle tracks')
    parser.add_argument('--subtitle-trace', action='store_true', help='write verbose subtitle selector diagnostics only inside the isolated test process')
    parser.add_argument('--subtitle-drop-placeholder-gap', action='store_true', help='diagnose existing subtitle scenarios while suppressing tagged qtdemux placeholder GAP events')
    args = parser.parse_args()
    if args.cutover_only and (not args.headless or any((args.loops_only, args.steps_only, args.sdk_steps_only,
            args.scrub_only, args.sdk_scrub_only, args.audio_only, args.amc_audio_only,
            args.sdk_audio_only, args.sdk_subtitles_only, args.rate_transitions_only))):
        parser.error('--cutover-only requires --headless and cannot be combined with another test mode')
    if args.short_subtitle_fixture and not (args.headless and args.sdk_subtitles_only and args.short_subtitle_fixture.is_file()):
        parser.error('--short-subtitle-fixture requires --headless --sdk-subtitles-only and an existing fixture')
    if args.loop_probe and not args.sdk_scrub_only:
        parser.error('--loop-probe requires --sdk-scrub-only')
    if (args.amc_whole_only or args.event_trace) and not args.amc_audio_only:
        parser.error('--amc-whole-only/--event-trace require --amc-audio-only')
    if args.rate_transitions_only and (not args.headless or args.amc_whole_only):
        parser.error('--rate-transitions-only requires --headless and excludes --amc-whole-only')
    if args.rate_transitions_only and any((args.loops_only, args.steps_only, args.sdk_steps_only,
            args.scrub_only, args.sdk_scrub_only, args.sdk_audio_only, args.sdk_subtitles_only)):
        parser.error('--rate-transitions-only cannot be combined with another verification mode')
    if args.subtitle_trace and not args.sdk_subtitles_only:
        parser.error('--subtitle-trace requires --sdk-subtitles-only')
    if args.subtitle_drop_placeholder_gap and not args.sdk_subtitles_only:
        parser.error('--subtitle-drop-placeholder-gap requires --sdk-subtitles-only')
    if (args.steps_only or args.sdk_steps_only or args.scrub_only or args.sdk_scrub_only) and not args.headless:
        parser.error('step/scrub verification requires --headless')
    if (args.audio_only or args.amc_audio_only or args.sdk_audio_only or args.sdk_subtitles_only) and not args.headless:
        parser.error('audio selection verification requires --headless')
    if sum((args.steps_only, args.sdk_steps_only, args.scrub_only, args.sdk_scrub_only, args.loops_only, args.audio_only, args.amc_audio_only, args.sdk_audio_only, args.sdk_subtitles_only)) > 1:
        parser.error('choose one verification mode')
    if not args.build_only and not args.device:
        parser.error('--device is required unless --build-only is used')
    output = ROOT / 'build/native-rate-test'
    output.mkdir(parents=True, exist_ok=True)
    artifact = args.artifact or ROOT / 'android/build/outputs/aar/android-debug.aar'
    library_prefix = 'lib' if artifact.suffix.lower() == '.apk' else 'jni'
    with zipfile.ZipFile(artifact) as archive:
        for name in ('libgstreamer_android.so', 'libplayback_native.so', 'libc++_shared.so'):
            (output / name).write_bytes(archive.read(library_prefix + '/arm64-v8a/' + name))
    print('native_library_sha256=' + hashlib.sha256((output / 'libplayback_native.so').read_bytes()).hexdigest(), flush=True)
    upstream = ROOT / '.upstream/android/arm64'
    compiler = args.ndk / 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++.cmd'
    run([compiler, '-std=c++17', '-O1', '-g', '-Wall', '-Wextra', '-shared', '-fPIC',
         '-I' + str(ROOT / 'android/src/main/cpp'),
         '-I' + str(upstream / 'include/gstreamer-1.0'),
         '-I' + str(upstream / 'include/glib-2.0'),
         '-I' + str(upstream / 'lib/glib-2.0/include'),
         ROOT / 'android/src/test/cpp/instant_rate_test.cpp',
         ROOT / 'android/src/test/cpp/event_trace.cpp',
         ROOT / 'android/src/test/cpp/audio_cutover_test.cpp',
         ROOT / 'android/src/test/cpp/frame_step_test.cpp',
         ROOT / 'android/src/test/cpp/video_scrub_test.cpp',
         ROOT / 'android/src/test/cpp/buffered_timeline_test.cpp',
         ROOT / 'android/src/main/cpp/video_scrub.cpp',
         ROOT / 'android/src/main/cpp/buffered_timeline.cpp',
         ROOT / 'android/src/main/cpp/frame_step.cpp',
         ROOT / 'android/src/main/cpp/segment_loop.cpp',
         ROOT / 'android/src/main/cpp/input_uri.cpp',
         '-L' + str(output), '-lplayback_native', '-lgstreamer_android', '-lc++_shared',
         '-Wl,-rpath,$ORIGIN', '-Wl,-Bsymbolic', '-o', output / 'libinstant_rate_test.so'])
    sdk = args.ndk.parent.parent
    android_jar = sdk / 'platforms/android-35/android.jar'
    java_helpers = sorted((ROOT / '.upstream/java').rglob('*.java'))
    run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android_jar, '-d', output,
         *java_helpers, *native_java_sources(), ROOT / 'android/src/test/device/PlaybackRecording.java'])
    run([sdk / 'build-tools/35.0.0/d8.bat', '--lib', android_jar,
         '--output', output / 'rate-test.jar', output / 'com/ai/playback/ratetest/NativeRateTest.class',
         output / 'com/ai/playback/ratetest/NativeRateShell.class',
         output / 'com/ai/playback/ratetest/NativeRateShell$1.class',
         output / 'com/ai/playback/ratetest/NativeRateInstrumentation.class',
         output / 'com/ai/playback/ratetest/NativeRateTestActivity.class',
         *sorted((output / 'com/ai/playback').glob('PlaybackRecording*.class')),
         *sorted((output / 'com/ai/playback/internal').glob('*.class')),
         *sorted((output / 'org/freedesktop/gstreamer').rglob('*.class'))])
    fixture = output / 'tone.mp4'
    if args.sdk_subtitles_only:
        from subtitle_fixture import generate
        generate(output)
    if not fixture.is_file():
        run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=128x96:rate=24',
             '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '60',
             '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-c:a', 'aac',
             '-ac', '1', '-movflags', '+faststart', fixture])
    assets = output / 'assets'
    assets.mkdir(exist_ok=True)
    shutil.copyfile(fixture, assets / 'tone.mp4')
    short_fixture = output / 'tone.mp4.short.mp4'
    if not short_fixture.is_file():
        run(['ffmpeg', '-v', 'error', '-i', fixture, '-t', '1.8', '-c', 'copy', short_fixture])
    shutil.copyfile(short_fixture, assets / 'tone.mp4.short.mp4')
    step_fixture = output / 'tone.mp4.steps.mp4'
    if not step_fixture.is_file():
        run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=128x96:rate=30',
             '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '2',
             '-vf', 'select=not(eq(mod(n\\,3)\\,1))', '-fps_mode', 'vfr',
             '-c:v', 'libx264', '-bf', '2', '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '1', step_fixture])
    probe = run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_entries',
                 'frame=pts_time,pict_type', '-of', 'json', step_fixture])
    import json
    decoded = json.loads(probe.stdout)['frames']
    assert any(frame['pict_type'] == 'B' for frame in decoded), 'fixture must contain B frames'
    pts_values = [int(Decimal(frame['pts_time']) * 1_000_000_000) for frame in decoded]
    assert len(set(b - a for a, b in zip(pts_values, pts_values[1:]))) > 1, 'fixture must have variable PTS intervals'
    step_pts = Path(str(step_fixture) + '.pts')
    step_pts.write_text(''.join(str(value) + '\n' for value in pts_values), encoding='utf-8')
    gpu_fixture = output / 'tone.mp4.gpu-steps.mp4'
    if not gpu_fixture.is_file():
        run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x240:rate=30',
             '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '2',
             '-vf', 'select=not(eq(mod(n\\,3)\\,1))', '-fps_mode', 'vfr',
             '-c:v', 'libx264', '-profile:v', 'main', '-level:v', '3.1', '-bf', '2',
             '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '1', gpu_fixture])
    gpu_probe = run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_entries',
                     'frame=pts_time,pict_type', '-of', 'json', gpu_fixture])
    gpu_frames = json.loads(gpu_probe.stdout)['frames']
    assert any(frame['pict_type'] == 'B' for frame in gpu_frames)
    Path(str(gpu_fixture) + '.pts').write_text(''.join(str(int(Decimal(frame['pts_time']) * 1_000_000_000)) + '\n'
                                                    for frame in gpu_frames), encoding='utf-8')
    if args.audio_only or args.amc_audio_only or args.sdk_audio_only:
        for suffix, audio_count in (('.silent.mp4', 0), ('.single.mp4', 1), ('.tracks.mkv', 2)):
            track_fixture = Path(str(fixture) + suffix)
            if not track_fixture.is_file():
                command = ['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x240:rate=30']
                for hz in (440, 880)[:audio_count]:
                    command += ['-f', 'lavfi', '-i', f'sine=frequency={hz}:sample_rate=48000']
                command += ['-t', '16', '-map', '0:v']
                for index in range(audio_count):
                    command += ['-map', f'{index+1}:a']
                command += ['-c:v', 'libx264', '-preset', 'ultrafast', '-profile:v', 'main', '-level:v', '3.1',
                            '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '1']
                if audio_count:
                    command += ['-metadata:s:a:0', 'title=中文原声', '-metadata:s:a:0', 'language=zho']
                if audio_count == 2:
                    command += ['-metadata:s:a:1', 'title=English commentary', '-metadata:s:a:1', 'language=eng']
                run(command + [track_fixture])
    scrub_fixture = output / 'tone.mp4.gpu-scrub.mp4'
    if not scrub_fixture.is_file():
        run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x240:rate=30',
             '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000', '-t', '12',
             '-vf', 'select=not(eq(mod(n\\,3)\\,1))', '-fps_mode', 'vfr',
             '-c:v', 'libx264', '-profile:v', 'main', '-level:v', '3.1', '-bf', '2', '-g', '60',
             '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-ac', '1', scrub_fixture])
    certificates = assets / 'ssl/certs'
    certificates.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ROOT / '.upstream/assets/ssl/certs/ca-certificates.crt', certificates / 'ca-certificates.crt')
    (output / 'AndroidManifest.xml').write_text('''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
        package="com.ai.playback.ratetest"><uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
        <application android:debuggable="true" android:hasCode="true" android:extractNativeLibs="true">
          <activity android:name="com.ai.playback.ratetest.NativeRateTestActivity" android:exported="true" android:label="Playback native test">
            <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
          </activity>
        </application>
        <instrumentation android:name="com.ai.playback.ratetest.NativeRateInstrumentation" android:targetPackage="com.ai.playback.ratetest"/>
        </manifest>''', encoding='utf-8')
    build_tools = sdk / 'build-tools/35.0.0'
    unsigned = output / 'rate-test-unsigned.apk'
    run([build_tools / 'aapt2.exe', 'link', '-I', android_jar, '--manifest', output / 'AndroidManifest.xml',
         '-o', unsigned])
    with zipfile.ZipFile(unsigned, 'a') as apk, zipfile.ZipFile(output / 'rate-test.jar') as dex:
        apk.writestr('classes.dex', dex.read('classes.dex'))
        # aapt2 on Windows may emit mixed separators for nested asset paths. ZIP entries must
        # use identical forward-slash paths in both local headers and the central directory.
        for asset in sorted(assets.rglob('*')):
            if asset.is_file():
                apk.write(asset, 'assets/' + asset.relative_to(assets).as_posix())
        for name in ('libgstreamer_android.so', 'libplayback_native.so', 'libc++_shared.so', 'libinstant_rate_test.so'):
            apk.write(output / name, 'lib/arm64-v8a/' + name)
    signed = output / 'rate-test.apk'
    run([build_tools / 'apksigner.bat', 'sign', '--ks', Path.home() / '.android/debug.keystore',
         '--ks-pass', 'pass:android', '--out', signed, unsigned])
    if args.build_only:
        print('Built test APK; no installation or device test performed:', signed)
        return
    adb = ['adb', '-s', args.device]
    if args.headless:
        # ART supplies the Android JNI runtime; a plain ELF process cannot initialize
        # the selected Android plugins. Output sinks are still silent test captures.
        remote = '/data/local/tmp/playback-rate-test'
        before_power = power_state(adb)
        print('device_wakefulness_before=' + before_power, flush=True)
        if before_power in ('Asleep', 'Dozing'):
            raise RuntimeError('Keep the device awake for paced output tests; no test was started. Device settings were not changed.')
        run(adb + ['shell', 'mkdir', '-p', remote])
        for name in ('rate-test.jar', 'libgstreamer_android.so', 'libplayback_native.so',
                     'libc++_shared.so', 'libinstant_rate_test.so', 'tone.mp4', 'tone.mp4.short.mp4',
                     'tone.mp4.steps.mp4', 'tone.mp4.steps.mp4.pts', 'tone.mp4.gpu-steps.mp4', 'tone.mp4.gpu-steps.mp4.pts',
                     'tone.mp4.gpu-scrub.mp4'):
            run(adb + ['push', output / name, remote + '/' + name])
        if args.sdk_subtitles_only:
            for name in ('subtitles.mp4', 'subtitles.mkv', 'subtitles-none.mp4', 'subtitles-dense.mkv', 'subtitles.mkv.offset-ms'):
                run(adb + ['push', output / name, remote + '/' + name])
        if args.short_subtitle_fixture:
            run(adb + ['push', args.short_subtitle_fixture, remote + '/short-subtitles.mp4'])
        if args.audio_only or args.amc_audio_only or args.sdk_audio_only:
            for suffix in ('.silent.mp4', '.single.mp4', '.tracks.mkv'):
                run(adb + ['push', Path(str(fixture) + suffix), remote + '/tone.mp4' + suffix])
        run_id = uuid.uuid4().hex
        print('run_id=' + run_id + ' mode=shell_art', flush=True)
        trace_path = output / ('subtitles-trace-' + run_id + '.log') if args.sdk_subtitles_only else None
        result = run_headless_session(adb, adb + ['shell', 'env', *(['PLAYBACK_STEPS_ONLY=1'] if args.steps_only else []),
            *(['PLAYBACK_CUTOVER_ONLY=1'] if args.cutover_only else []),
            *(['PLAYBACK_SCRUB_ONLY=1'] if args.scrub_only else []),
            *(['PLAYBACK_TEST_LOOP_PROBE=1'] if args.loop_probe else []),
            *(['PLAYBACK_AUDIO_ONLY=1'] if args.audio_only or args.amc_audio_only else []),
            *(['PLAYBACK_AMC_AUDIO=1'] if args.amc_audio_only else []),
            *(['PLAYBACK_AMC_WHOLE_ONLY=1'] if args.amc_whole_only else []),
            *(['PLAYBACK_EVENT_TRACE=1'] if args.event_trace else []),
            *(['PLAYBACK_RATE_TRANSITIONS_ONLY=1'] if args.rate_transitions_only else []),
            *(['PLAYBACK_SDK_AUDIO_ONLY=1'] if args.sdk_audio_only else []),
            *(['PLAYBACK_SDK_SUBTITLES_ONLY=1'] if args.sdk_subtitles_only else []),
            *(['PLAYBACK_TEST_SHORT_SUBTITLE_FIXTURE=1'] if args.short_subtitle_fixture else []),
            *(['PLAYBACK_SUBTITLE_TRACE=1'] if args.subtitle_trace else []),
            *(['PLAYBACK_TEST_TEXT_DROP_GAP=1'] if args.subtitle_drop_placeholder_gap else []),
            *(['PLAYBACK_SDK_SCRUB_ONLY=1'] if args.sdk_scrub_only else []),
            *(['PLAYBACK_SDK_STEPS_ONLY=1'] if args.sdk_steps_only else []), 'LD_LIBRARY_PATH=' + remote,
            'CLASSPATH=' + remote + '/rate-test.jar', 'app_process', '/system/bin',
            'com.ai.playback.ratetest.NativeRateShell', remote, str(args.loops_only).lower()],
            subtitle_log=trace_path)
        if args.short_subtitle_fixture:
            (output / ('short-subtitles-' + run_id + '.log')).write_bytes(result.stdout)
        elif args.sdk_subtitles_only:
            (output / ('subtitle-session-' + run_id + '.log')).write_bytes(result.stdout)
        print(result.stdout.decode('utf-8', errors='replace'), flush=True)
        if args.sdk_subtitles_only:
            if args.subtitle_trace:
                trace = subprocess.run(adb + ['exec-out', 'cat', remote + '/subtitle-selector.log'],
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True, timeout=15).stdout
                (output / ('subtitle-selector-' + run_id + '.log')).write_bytes(trace)
            pid = re.search(rb'SUBTITLE_TEST_PID=(\d+)', result.stdout)
            if pid:
                threadtime = re.compile(rb'^\d\d-\d\d\s+\S+\s+' + pid.group(1) + rb'\s+')
                trace_path.write_bytes(b''.join(line for line in trace_path.read_bytes().splitlines(keepends=True)
                    if threadtime.match(line)))
                print('subtitle_transition_trace=' + str(trace_path), flush=True)
                if not trace_path.stat().st_size:
                    print('subtitle_transition_trace=UNAVAILABLE; no test-PID records received. '
                          'Frame/cue assertions remain independent; do not infer boundary-log timings.', flush=True)
        if args.sdk_steps_only or args.sdk_scrub_only or args.sdk_audio_only or args.sdk_subtitles_only:
            after_power = power_state(adb)
            print('device_wakefulness_after=' + after_power, flush=True)
            assert after_power not in ('Asleep', 'Dozing'), 'device slept during GPU output verification'
            marker = (b'PASS: short embedded subtitles' if args.short_subtitle_fixture else
                      b'PASS: production JNI embedded text subtitles' if args.sdk_subtitles_only else
                      b'PASS: production JNI audio selection' if args.sdk_audio_only else
                      b'PASS: production JNI GPU scrub' if args.sdk_scrub_only else b'PASS: production JNI hardware decode')
            assert result.returncode == 0 and marker in result.stdout, 'JNI/GPU verification failed'
            print('run_id=' + run_id + ' native_gpu_result=PASS', flush=True)
            return
        capture = subprocess.run(adb + ['exec-out', 'cat', remote + '/tone.mp4.result.log'],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True).stdout
        (output / 'result.log').write_bytes(capture)
        print(capture.decode('utf-8', errors='replace'), flush=True)
        after_power = power_state(adb)
        print('device_wakefulness_after=' + after_power, flush=True)
        assert after_power not in ('Asleep', 'Dozing'), 'device slept during paced output test; timing result is not accepted'
        marker = (b'PASS: isolated audio cutover and seek concurrency' if args.cutover_only else
                  b'PASS: complete rate transitions' if args.rate_transitions_only else
                  b'PASS: MediaCodec audio factories' if args.amc_audio_only else
                  b'PASS: audio catalog' if args.audio_only else
                  b'PASS: video scrub coalesces' if args.scrub_only else
                  b'PASS: frame steps match' if args.steps_only else b'PASS: real playbin queues')
        assert result.returncode == 0 and marker in capture, 'headless native integration failed'
        print('run_id=' + run_id + ' native_result=PASS', flush=True)
        return
    # Incremental APK installs can leave this vendor device waiting for native-library pages.
    # Use a fully transferred APK so loading the test libraries cannot depend on an install stream.
    run(adb + ['install', '--no-incremental', '-r', signed])
    # A directly launched, visible Activity also works on vendors that freeze instrumentation
    # before its startActivitySync can be delivered. Keep the status page foreground while running.
    run_id = uuid.uuid4().hex
    run(adb + ['shell', 'am', 'force-stop', 'com.ai.playback.ratetest'])
    run(adb + ['shell', 'am', 'start', '-W', '-n', 'com.ai.playback.ratetest/.NativeRateTestActivity',
        '--ez', 'run_test', 'true', '--ez', 'loops_only', str(args.loops_only).lower(), '--es', 'run_id', run_id])
    deadline = time.monotonic() + 240
    launched = time.monotonic()
    outcome = b''
    while time.monotonic() < deadline:
        outcome = subprocess.run(adb + ['exec-out', 'run-as', 'com.ai.playback.ratetest', 'cat', 'files/test-status.txt'],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout
        if ('run_id=' + run_id + ' ').encode() in outcome:
            break
        if time.monotonic() - launched > 3:
            pid = subprocess.run(adb + ['shell', 'pidof', 'com.ai.playback.ratetest'],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout.strip()
            if not pid:
                outcome = ('run_id=' + run_id + ' native_result=FAIL process_exited\n').encode()
                break
        time.sleep(1)
    else:
        run(adb + ['shell', 'am', 'force-stop', 'com.ai.playback.ratetest'])
        raise TimeoutError('visible native test did not finish within 240 seconds')
    print(outcome.decode('utf-8', errors='replace'), flush=True)
    capture = subprocess.run(adb + ['exec-out', 'run-as', 'com.ai.playback.ratetest',
        'cat', 'files/tone.mp4.result.log'], stdout=subprocess.PIPE, check=True).stdout
    (output / 'result.log').write_bytes(capture)
    print(capture.decode('utf-8', errors='replace'), flush=True)
    assert b'native_result=PASS' in outcome and re.search(rb'^PASS:', capture, re.M), 'missing native test completion'


if __name__ == '__main__':
    main()
