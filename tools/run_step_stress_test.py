"""Repeat the unchanged production GPU/VFR/EOF/2x-loop assertions, comparing exact artifacts.

Build the existing NativeRate test inputs first with run_native_rate_test.py --build-only.
No installation or business UI; finite iterations, process-scoped diagnostic opt-in, wake keys.
Every failed iteration remains a failed result even if a later diagnostic replay passes.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import zipfile

from run_frame_capture_test import run, digest

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True)
    parser.add_argument('--artifact', type=Path, default=ROOT / 'android/build/outputs/aar/android-debug.aar')
    parser.add_argument('--baseline', type=Path, required=True)
    parser.add_argument('--rounds', type=int, default=10)
    parser.add_argument('--gst-debug', action='store_true', help='Process-scoped upstream warning diagnostics for generated fixtures only')
    args = parser.parse_args()
    if not 1 <= args.rounds <= 20: parser.error('--rounds must be 1..20')
    out = ROOT / 'build/verification/step-stress' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True); print('EVIDENCE=' + str(out), flush=True)
    prepared = ROOT / 'build/native-rate-test'
    fixture_names = ['rate-test.jar', 'libinstant_rate_test.so',
                     'tone.mp4.gpu-steps.mp4', 'tone.mp4.gpu-steps.mp4.pts']
    sources = [ROOT / 'android/src/test/device' / name for name in ['NativeStepSession.java', 'NativeRateShell.java']]
    inputs = {'device': args.device, 'rounds_per_artifact': args.rounds,
              'test_sources': {str(path.relative_to(ROOT)): digest(path) for path in sources},
              'fixture_inputs': {name: digest(prepared / name) for name in fixture_names}}
    adb = ['adb', '-s', args.device]; targets = {}
    def stop_owned(remote):
        # Terminating the local adb client alone can leave its ART/codec process alive.
        # Match both class and unique scratch directory before stopping only this test.
        listing = run(adb + ['shell', 'ps', '-A', '-o', 'PID,ARGS'])
        for line in listing.splitlines():
            if 'com.ai.playback.ratetest.NativeRateShell' not in line or remote not in line: continue
            pid = line.split()[0]
            if not pid.isdecimal(): continue
            identity = subprocess.run(adb + ['exec-out', 'cat', '/proc/' + pid + '/cmdline'],
                                      stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            if remote.encode() in identity.stdout and b'com.ai.playback.ratetest.NativeRateShell' in identity.stdout:
                run(adb + ['shell', 'kill', '-TERM', pid])
    for name, artifact in [('baseline', args.baseline), ('current', args.artifact)]:
        prefix = 'lib' if artifact.suffix.lower() == '.apk' else 'jni'
        folder = out / name; folder.mkdir()
        with zipfile.ZipFile(artifact) as archive:
            for library in ['libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so']:
                (folder / library).write_bytes(archive.read(prefix + '/arm64-v8a/' + library))
        remote = '/data/local/tmp/playback-steps-' + uuid.uuid4().hex[:12]
        run(adb + ['shell', 'mkdir', '-p', remote])
        for path in [*folder.glob('*.so'), *(prepared / name for name in fixture_names)]:
            run(adb + ['push', path, remote + '/' + path.name])
        targets[name] = remote
        inputs[name] = {'artifact': str(artifact), 'artifact_sha256': digest(artifact),
                        'native_sha256': digest(folder / 'libplayback_native.so'), 'remote': remote}
    (out / 'inputs.json').write_text(json.dumps(inputs, indent=2), encoding='utf-8')
    results = []
    for iteration in range(args.rounds):
        # Alternate order as well as artifact, so later rounds are not all one version.
        for name in (['current', 'baseline'] if iteration % 2 == 0 else ['baseline', 'current']):
            remote = targets[name]; started = time.monotonic()
            log = out / f'{iteration:02d}-{name}.log'
            # Reuse the existing test-only direct-to-file upstream logger. Vendor logd
            # can discard native logs; no production logger or device property changes.
            diagnostic_env = ['GST_DEBUG=2', 'GST_DEBUG_NO_COLOR=1',
                              'PLAYBACK_SUBTITLE_TRACE=1'] if args.gst_debug else []
            command = adb + ['shell', 'env', *diagnostic_env, 'PLAYBACK_SDK_STEPS_ONLY=1', 'PLAYBACK_TEST_ERROR_DETAILS=1',
                'LD_LIBRARY_PATH=' + remote, 'CLASSPATH=' + remote + '/rate-test.jar',
                'app_process', '/system/bin', 'com.ai.playback.ratetest.NativeRateShell', remote, 'false']
            row = {'iteration': iteration, 'name': name, 'command': command, 'log': str(log),
                   'native_sha256': inputs[name]['native_sha256'], 'status': 'RUNNING'}
            results.append(row)
            def save(): (out / 'results.json').write_text(json.dumps(results, indent=2), encoding='utf-8')
            save()
            run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
            process = None
            trace = None
            try:
                with log.open('wb') as stream, (out / f'{iteration:02d}-{name}-trace.log').open('wb') as diagnostics:
                    trace = subprocess.Popen(adb + ['logcat', '-v', 'threadtime', '-s', 'PlaybackError:E', 'PlaybackSync:I'],
                                             stdout=diagnostics, stderr=subprocess.STDOUT)
                    try:
                        process = subprocess.Popen(command, stdout=stream, stderr=subprocess.STDOUT)
                        while process.poll() is None:
                            if time.monotonic() - started > 45: raise RuntimeError('step test deadline exceeded')
                            run(adb + ['shell', 'input', 'keyevent', 'KEYCODE_WAKEUP', 'KEYCODE_SHIFT_LEFT'])
                            time.sleep(1)
                    finally:
                        try:
                            if process is not None and process.poll() is None:
                                try: stop_owned(remote)
                                finally:
                                    process.terminate()
                                    try: process.wait(timeout=10)
                                    except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=10)
                        finally:
                            trace.terminate()
                            try: trace.wait(timeout=10)
                            except subprocess.TimeoutExpired: trace.kill(); trace.wait(timeout=10)
                text = log.read_text(encoding='utf-8', errors='replace')
                ok = process.returncode == 0 and 'PASS: production JNI hardware decode' in text
                row.update({'exit': process.returncode, 'status': 'PASS' if ok else 'FAIL',
                            'elapsed_s': round(time.monotonic() - started, 3)})
                print(f'round={iteration} artifact={name} result={row["status"]} elapsed={row["elapsed_s"]}', flush=True)
            except BaseException as failure:
                row.update({'status': 'FAIL', 'error': repr(failure), 'elapsed_s': round(time.monotonic() - started, 3)})
                save(); raise
            finally:
                if args.gst_debug:
                    try:
                        run(adb + ['pull', remote + '/subtitle-selector.log',
                                   out / f'{iteration:02d}-{name}-upstream.log'])
                    except Exception as failure:
                        row['diagnostic_collection_error'] = repr(failure)
                        save()
            save()
        if any(row['status'] != 'PASS' for row in results[-2:]):
            raise RuntimeError('step failure preserved with counterpart comparison: ' + str(out))
    print('PASS: bounded old/current GPU step comparison; no claim of eliminating an unreproduced defect; evidence=' + str(out), flush=True)


if __name__ == '__main__': main()
