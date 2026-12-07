"""Build a copied, Maven-only consumer; optionally run its real-Surface UI checks on a device.

Publish the SDK first. This tool never builds/replaces the playback kernel, installs JustSoSo,
changes device settings, or obtains an SDK from another project/global mavenLocal repository.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from threading import Event, Thread
from queue import Queue, Empty
import time
import uuid
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'com.ai.playback.sample'


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def command(args, *, log=None, env=None, timeout=600, expected_failure=False, stderr_log=None):
    args = list(map(str, args))
    print(subprocess.list2cmdline(args), flush=True)
    if log:
        with Path(log).open('wb') as stream:
            result = subprocess.run(args, stdout=stream, stderr=subprocess.STDOUT,
                                    timeout=timeout, env=env)
        result.stdout = Path(log).read_bytes()
    else:
        result = subprocess.run(args, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE if stderr_log else subprocess.STDOUT,
                                timeout=timeout, env=env)
    if stderr_log:
        # Binary pixels/PCM must never be mixed with decoder diagnostics.
        Path(stderr_log).write_bytes(result.stderr)
        if result.stderr.strip():
            raise RuntimeError(f'Media analysis reported errors; see {stderr_log}')
    if result.returncode and not expected_failure:
        print(result.stdout.decode('utf-8', errors='replace')[-12000:], flush=True)
        result.check_returncode()
    return result


def write_json(path, value):
    Path(path).write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')


def run_instrumentation(adb, run_id, log, timeout=240, network_base=None, cache_media_url=None, subtitle_notice_url=None):
    """Launch from the host after the in-process monitor is ready; retain a finite deadline."""
    args = adb + ['shell', 'am', 'instrument', '-w', '-r', '-e', 'run_id', run_id,
                  *(['-e', 'network_base', network_base] if network_base else []),
                  *(['-e', 'cache_media_url', cache_media_url] if cache_media_url else []),
                  *(['-e', 'subtitle_notice_url', subtitle_notice_url] if subtitle_notice_url else []),
                  PACKAGE + '.test/com.ai.playback.sample.test.SampleInstrumentation']
    print(subprocess.list2cmdline(args), flush=True)
    lines, pending = [], Queue()
    process = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    def read():
        with Path(log).open('wb') as stream:
            for line in process.stdout:
                stream.write(line)
                stream.flush()
                pending.put(line)
        pending.put(None)
    reader = Thread(target=read, daemon=True)
    reader.start()
    deadline, launched, foregrounded = time.monotonic() + timeout, False, False
    try:
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise subprocess.TimeoutExpired(args, timeout)
            try: line = pending.get(timeout=min(remaining, 1))
            except Empty: continue
            if line is None: break
            lines.append(line)
            if b'sample_status=READY_TO_LAUNCH' in line:
                assert not launched, 'duplicate launch readiness'
                launched = True
                command(adb + ['shell', 'am', 'start', '-f', '0x10008000', '-n',
                               PACKAGE + '/.PlayerActivity'], timeout=15)
            elif b'sample_status=READY_TO_FOREGROUND' in line:
                assert launched and not foregrounded, 'unexpected foreground request'
                foregrounded = True
                command(adb + ['shell', 'am', 'start', '-f', '0x10020000', '-n',
                               PACKAGE + '/.PlayerActivity'], timeout=15)
        code = process.wait(timeout=max(.1, deadline - time.monotonic()))
        assert launched, 'instrumentation did not request its Activity launch'
        return subprocess.CompletedProcess(args, code, b''.join(lines))
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=5)
        reader.join(timeout=5)
        assert not reader.is_alive(), 'instrumentation log reader did not exit'


def verify_package(aar, apk):
    with zipfile.ZipFile(aar) as source, zipfile.ZipFile(apk) as consumer:
        libraries = [p for p in source.namelist() if p.startswith('jni/arm64-v8a/') and p.endswith('.so')]
        assert len(libraries) == 3, libraries
        hashes = {}
        for entry in libraries:
            target = entry.replace('jni/', 'lib/', 1)
            assert source.read(entry) == consumer.read(target), f'native differs: {target}'
            hashes[target] = hashlib.sha256(source.read(entry)).hexdigest()
        assets = [p for p in source.namelist() if p.startswith('assets/') and not p.endswith('/')]
        assert any(p.endswith('ca-certificates.crt') for p in assets), 'missing certificate input'
        licenses = [p for p in assets if p.startswith('assets/third_party/gstreamer/')]
        assert licenses and any(p.endswith('README-LICENSE-INFO.txt') for p in licenses), 'missing license inputs'
        for entry in assets:
            assert source.read(entry) == consumer.read(entry), f'asset differs: {entry}'
    return {'aar_sha256': digest(aar), 'apk_sha256': digest(apk),
            'native': hashes, 'identical_assets': len(assets)}


def analyze_movie(path, device_report):
    # This checks the recorded output, independently of command acknowledgments or log messages.
    import numpy as np
    probe = json.loads(command(['ffprobe', '-v', 'error', '-show_streams', '-show_format', '-of', 'json', path]).stdout)
    video = next(s for s in probe['streams'] if s['codec_type'] == 'video')
    audio = next(s for s in probe['streams'] if s['codec_type'] == 'audio')
    assert (video['width'], video['height'], video['codec_name'], audio['codec_name']) == (640, 360, 'h264', 'aac')
    times = json.loads(command(['ffprobe', '-v', 'error', '-select_streams', 'v', '-show_frames',
        '-show_entries', 'frame=best_effort_timestamp_time', '-of', 'json', path]).stdout)
    pts = np.array([float(f['best_effort_timestamp_time']) for f in times['frames']])
    assert len(pts) > 60 and np.all(np.diff(pts) > 0), 'recording frame timestamps'
    assert abs(pts[0]) < .002, 'recording origin'
    # Scale only this independent analysis, never the actual playback/recording path.
    decoded = command(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:v:0', '-vsync', '0',
        '-vf', 'scale=160:90', '-pix_fmt', 'rgb24', '-enc_time_base', '-1', '-f', 'rawvideo', '-'],
        stderr_log=path.parent / 'video-decode-errors.log').stdout
    frames = np.frombuffer(decoded, np.uint8).reshape(-1, 90, 160, 3)
    assert len(frames) == len(pts)
    marks = {k: value / 1000 for k, value in device_report['record_marks_ms'].items()}

    def chroma(start, end):
        selected = frames[(pts >= start) & (pts < end), 25:65, 45:115].astype(float)
        assert len(selected) >= 5, ('insufficient stable frames', start, end)
        return float(np.mean(selected.max(axis=3) - selected.min(axis=3)))

    color_before = chroma(.35, marks['gray'] - .25)
    gray = chroma(marks['gray'] + .5, marks['color'] - .25)
    color_after = chroma(marks['color'] + .6, marks['end'] - .25)
    assert color_before > 20 and gray < 5 and color_after > 20, (color_before, gray, color_after)
    audio_data = command(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:0', '-ar', '48000',
        '-ac', '1', '-f', 'f32le', '-'], stderr_log=path.parent / 'audio-decode-errors.log').stdout
    pcm = np.frombuffer(audio_data, np.float32)

    def rms(start, end):
        selected = pcm[int(start*48000):int(end*48000)]
        assert len(selected) > 4800
        return float(np.sqrt(np.mean(selected**2)))

    sound_before = rms(.4, marks['gray'] - .25)
    quiet = rms(marks['mute'] + 1.0, marks['sound'] - .2)
    sound_after = rms(marks['sound'] + 1.0, marks['end'] - .2)
    assert sound_before > .005 and quiet < .0003 and sound_after > .005, (sound_before, quiet, sound_after)
    duration = float(probe['format']['duration'])
    assert abs(duration - marks['end']) < .6, ('real-time output duration', duration, marks['end'])
    return {'result': 'PASS', 'duration_seconds': duration, 'frames': len(pts),
            'chroma_before_gray_after': [color_before, gray, color_after],
            'rms_before_mute_after': [sound_before, quiet, sound_after],
            'limits': 'Software output and stable windows; not physical speaker/display or a new A/V sync test.'}


@contextmanager
def keep_awake(adb):
    stop, errors = Event(), []
    def tick():
        while not stop.is_set():
            try:
                command(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'], timeout=15)
                # Some vendor builds do not count SHIFT as user activity. This
                # one-pixel edge gesture has no player action but resets idle time.
                command(adb + ['shell', 'input', 'swipe', '1', '200', '1', '201', '50'], timeout=15)
            except Exception as error:
                errors.append(str(error))
            stop.wait(5)
    worker = Thread(target=tick, daemon=True)
    worker.start()
    try:
        yield errors
    finally:
        stop.set()
        worker.join(timeout=20)
        if worker.is_alive():
            raise RuntimeError('wake-up helper did not exit')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--repository', type=Path, default=ROOT / 'build/repository')
    parser.add_argument('--version', default='0.1.0')
    parser.add_argument('--session-cache-probe', action='store_true', help='include the public cache probe in the isolated app build')
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--device', help='Explicitly install and run only the independent sample on this device')
    mode.add_argument('--build-only', action='store_true')
    mode.add_argument('--prepare-only', action='store_true')
    args = parser.parse_args()
    run_id = time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8]
    output = ROOT / 'build/verification/sdk-distribution' / run_id
    output.mkdir(parents=True)
    result = {'result': 'IN_PROGRESS', 'run_id': run_id, 'sdk_commit': command(['git', '-C', ROOT, 'rev-parse', 'HEAD']).stdout.decode().strip(),
              'sdk_worktree': command(['git', '-C', ROOT, 'status', '--short']).stdout.decode(),
              'session_cache_probe': args.session_cache_probe, 'variants': {}}
    print(f'Evidence: {output}', flush=True)
    try:
        coordinate = Path('com/ai/media/playback-android') / args.version
        published = args.repository.resolve() / coordinate
        aar_name = f'playback-android-{args.version}.aar'
        assert (published / aar_name).is_file(), 'Publish SDK to the requested file Maven repository first'
        repository = output / 'repository'
        shutil.copytree(published, repository / coordinate)
        result['publication_files'] = {p.name: digest(p) for p in (repository / coordinate).iterdir() if p.is_file()}
        pom = ET.parse(published / f'playback-android-{args.version}.pom')
        ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
        dependencies = [(d.findtext('m:groupId', namespaces=ns), d.findtext('m:artifactId', namespaces=ns))
                        for d in pom.findall('m:dependencies/m:dependency', ns)]
        assert ('org.jetbrains.kotlinx', 'kotlinx-coroutines-core') in dependencies
        assert ('org.jetbrains.kotlinx', 'kotlinx-coroutines-android') in dependencies
        consumer = output / 'consumer'
        shutil.copytree(ROOT / 'sample', consumer, ignore=shutil.ignore_patterns('build', '.gradle', '.kotlin', '.idea', 'local.properties'))
        result['sample_source_files'] = {str(p.relative_to(consumer)).replace('\\', '/'): digest(p)
                                         for p in consumer.rglob('*') if p.is_file()}
        assets = consumer / 'app/build/generated/smokeAssets'
        assets.mkdir(parents=True)
        fixture = assets / 'fixture.mp4'
        command(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-y', '-f', 'lavfi', '-i',
            'testsrc2=size=640x360:rate=30:duration=12', '-f', 'lavfi', '-i',
            'sine=frequency=660:sample_rate=48000:duration=12', '-c:v', 'libx264', '-preset', 'veryfast',
            '-pix_fmt', 'yuv420p', '-g', '60', '-bf', '2', '-c:a', 'aac', '-b:a', '128k',
            '-movflags', '+faststart', '-shortest', fixture], log=output / 'fixture.log')
        result['fixture_sha256'] = digest(fixture)
        result['fixture_source'] = 'FFmpeg-generated 12s H264/AAC testsrc2 and 660Hz tone, no external video'
        if args.prepare_only:
            result['result'] = 'PREPARED_ONLY'
            return

        environment = os.environ.copy()
        environment['ANDROID_HOME'] = str(args.sdk.resolve())
        environment['ANDROID_SDK_ROOT'] = str(args.sdk.resolve())
        java = Path(environment['JAVA_HOME']) / 'bin/java.exe' if environment.get('JAVA_HOME') and os.name == 'nt' else 'java'
        gradle = [java, '-classpath', consumer / 'gradle/wrapper/gradle-wrapper.jar',
                  'org.gradle.wrapper.GradleWrapperMain', '-p', consumer, '--console=plain', '--no-daemon',
                  f'-PplaybackMavenRepository={repository.as_posix()}', f'-PplaybackSdkVersion={args.version}',
                  *(['-PsampleSessionCacheProbe=true'] if args.session_cache_probe else [])]
        command(gradle + [':app:assembleDebug', ':app:assembleRelease', ':app:assembleDebugAndroidTest',
                         ':app:verifySdkDistribution'], log=output / 'consumer-build.log', env=environment)
        command(gradle + ['-PsampleTestBuildType=release', ':app:assembleReleaseAndroidTest'],
                log=output / 'release-test-build.log', env=environment)
        aar = repository / coordinate / aar_name
        for variant in ('debug', 'release'):
            apk = consumer / f'app/build/outputs/apk/{variant}/app-{variant}.apk'
            resolved = consumer / f'app/build/reports/sdk-distribution/{variant}.tsv'
            lines = resolved.read_text().splitlines()
            sdk_line = next(line for line in lines if line.startswith(f'com.ai.media:playback-android:{args.version}\t'))
            actual = Path(sdk_line.split('\t', 1)[1])
            assert digest(actual) == digest(aar), 'Resolver used a different AAR'
            assert any('kotlinx-coroutines-android:' in line for line in lines), 'Missing Android dispatcher runtime'
            assert all(not line.startswith('project ') for line in lines), 'Source project substitution'
            result['variants'][variant] = verify_package(aar, apk)
            result['variants'][variant]['dependencies'] = lines
        mapping = consumer / 'app/build/outputs/mapping/release/mapping.txt'
        assert mapping.is_file() and mapping.stat().st_size > 0, 'R8 did not run'
        result['release_mapping_sha256'] = digest(mapping)

        empty_repository = output / 'empty-repository'
        empty_repository.mkdir()
        negative = command(gradle + [f'-PplaybackMavenRepository={empty_repository.as_posix()}', ':app:verifySdkDistribution'],
                           log=output / 'missing-publication.log', env=environment, expected_failure=True)
        assert negative.returncode != 0 and f'Could not find com.ai.media:playback-android:{args.version}'.encode() in negative.stdout, 'Missing publication did not fail as expected'
        result['missing_publication'] = 'Expected resolution failure: no cached/source fallback'
        if args.build_only:
            result['result'] = 'BUILD_AND_PACKAGING_PASS_DEVICE_NOT_RUN'
            return

        adb = [str(args.sdk / 'platform-tools/adb.exe' if os.name == 'nt' else args.sdk / 'platform-tools/adb'), '-s', args.device]
        state = command(adb + ['get-state'], timeout=15).stdout.decode().strip()
        assert state == 'device', state
        with keep_awake(adb) as wake_errors:
            for variant in ('debug', 'release'):
                variant_output = output / variant
                variant_output.mkdir()
                apk = consumer / f'app/build/outputs/apk/{variant}/app-{variant}.apk'
                test_apk = consumer / f'app/build/outputs/apk/androidTest/{variant}/app-{variant}-androidTest.apk'
                # Only these two isolated sample packages are installed, never the business APK.
                for install in (apk, test_apk):
                    installed = command(adb + ['install', '-r', '-t', install], log=variant_output / f'install-{install.name}.log', timeout=120)
                    assert b'Success' in installed.stdout, 'sample installation did not succeed'
                for package, local in ((PACKAGE, apk), (PACKAGE + '.test', test_apk)):
                    remote = command(adb + ['shell', 'pm', 'path', package], timeout=15).stdout.decode().strip().splitlines()
                    assert len(remote) == 1 and remote[0].startswith('package:'), remote
                    installed_apk = variant_output / f'installed-{package}.apk'
                    command(adb + ['pull', remote[0][len('package:'):].strip(), installed_apk], timeout=40)
                    assert digest(installed_apk) == digest(local), 'installed APK differs'
                device_run = variant + '-' + run_id
                trace_path = variant_output / 'device.log'
                with trace_path.open('wb') as trace:
                    reader = subprocess.Popen(adb + ['logcat', '-v', 'threadtime', '-T', '1',
                        'PlaybackSample:I', 'PlaybackSampleTest:I', '*:E'], stdout=trace, stderr=subprocess.STDOUT)
                    try:
                        execution = run_instrumentation(adb, device_run, variant_output / 'instrumentation.log')
                    finally:
                        reader.terminate()
                        try: reader.wait(timeout=5)
                        except subprocess.TimeoutExpired: reader.kill(); reader.wait(timeout=5)
                        # A failed/timed-out instrumentation must not leave a sample player running.
                        command(adb + ['shell', 'am', 'force-stop', PACKAGE], timeout=20)
                remote_output = f'/sdcard/Android/data/{PACKAGE}/files/verification/{device_run}'
                command(adb + ['pull', remote_output, variant_output / 'device-output'], timeout=60)
                report_path = variant_output / 'device-output/result.json'
                device_report = json.loads(report_path.read_text(encoding='utf-8'))
                result['variants'][variant]['device'] = device_report
                assert execution.returncode == 0 and b'sample_result=PASS' in execution.stdout and device_report['result'] == 'PASS', device_report
                analyzed = analyze_movie(variant_output / 'device-output/recording.mp4', device_report)
                write_json(variant_output / 'recording-analysis.json', analyzed)
                result['variants'][variant]['recording_analysis'] = analyzed
                print(f'{variant}: real-Surface Maven sample PASS', flush=True)
            assert not wake_errors, wake_errors
        result['result'] = 'PASS'
    except BaseException as error:
        result['result'] = 'FAIL'
        result['failure'] = repr(error)
        raise
    finally:
        write_json(output / 'result.json', result)
        print(f'{result["result"]}: {output / "result.json"}', flush=True)


if __name__ == '__main__':
    main()
