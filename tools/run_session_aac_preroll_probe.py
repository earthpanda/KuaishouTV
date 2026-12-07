"""Measure MediaCodec AAC-LC restart PCM against a continuous synthetic decode.

This experiment does not test the SDK, all AAC formats, hardware devices,
audibility, seek behavior, or prove a universal decoder preroll requirement.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess
import time
import uuid

from run_sdk_sample_test import keep_awake

ROOT = Path(__file__).resolve().parents[1]


def run(args, timeout=60):
    proc = subprocess.run([str(arg) for arg in args], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=timeout)
    text = proc.stdout.decode('utf-8', errors='replace')
    if proc.returncode:
        raise RuntimeError(f'exit={proc.returncode}: {text[-5000:]}')
    return text


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def adts_frames(data, expected_channels):
    frames = []
    pos = 0
    while pos < len(data):
        if len(data) - pos < 7 or data[pos] != 0xff or data[pos + 1] & 0xf6 != 0xf0:
            raise ValueError('invalid ADTS sync/header')
        profile = (data[pos + 2] >> 6) + 1
        frequency = (data[pos + 2] >> 2) & 15
        channels = ((data[pos + 2] & 1) << 2) | (data[pos + 3] >> 6)
        length = ((data[pos + 3] & 3) << 11) | (data[pos + 4] << 3) | (data[pos + 5] >> 5)
        if profile != 2 or frequency != 3 or channels != expected_channels or data[pos + 6] & 3:
            raise ValueError('fixture must be 48 kHz AAC-LC, one block per ADTS frame')
        if length < 7 or length > len(data) - pos:
            raise ValueError('invalid ADTS frame length')
        frames.append(data[pos:pos + length])
        pos += length
    return frames


def compare(baseline, candidate, target, preroll, frame_count, channels):
    frame_bytes = 1024 * channels * 2  # signed 16-bit; verified on device.
    reference = baseline[target * frame_bytes:(target + frame_count) * frame_bytes]
    actual = candidate[preroll * frame_bytes:(preroll + frame_count) * frame_bytes]
    if len(reference) != frame_count * frame_bytes or len(actual) != len(reference):
        raise ValueError('decoded PCM is shorter than the compared packet window')
    left = [x[0] for x in struct.iter_unpack('<h', reference)]
    right = [x[0] for x in struct.iter_unpack('<h', actual)]
    frames = []
    for frame in range(frame_count):
        a = left[frame * 1024 * channels:(frame + 1) * 1024 * channels]
        b = right[frame * 1024 * channels:(frame + 1) * 1024 * channels]
        diff = [x - y for x, y in zip(a, b)]
        frames.append({'reference_rms': round(math.sqrt(sum(x*x for x in a) / len(a)), 3),
                       'difference_rms': round(math.sqrt(sum(x*x for x in diff) / len(diff)), 3),
                       'max_abs_difference': max(map(abs, diff))})
    return frames


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', required=True, type=Path)
    parser.add_argument('--device', required=True)
    parser.add_argument('--channels', type=int, choices=(1, 2), default=1)
    parser.add_argument('--targets', type=int, nargs='+', default=[2, 50, 150])
    parser.add_argument('--prerolls', type=int, nargs='+', default=[0, 1, 2])
    parser.add_argument('--disable-pns', action='store_true', help='disable encoder perceptual noise substitution for comparison')
    args = parser.parse_args()
    out = ROOT / 'build/verification/session-aac-preroll' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
    out.mkdir(parents=True)
    print('verification_directory=' + str(out), flush=True)
    result = {'device': args.device, 'channels': args.channels, 'encoder_pns_disabled': args.disable_pns,
              'scope': 'isolated MediaCodec synthetic AAC-LC PCM measurement; not SDK playback'}
    try:
        source = out / 'source.aac'
        noise = 'anoisesrc=color=white:sample_rate=48000:amplitude=0.3:seed=42'
        if args.channels == 2:
            noise = (noise + '[left];anoisesrc=color=white:sample_rate=48000:amplitude=0.3:seed=43[right];'
                     '[left][right]amerge=inputs=2')
        run(['ffmpeg', '-n', '-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', noise, '-t', '6',
             '-c:a', 'aac', '-profile:a', 'aac_low', '-b:a', '128k',
             *(['-aac_pns', '0'] if args.disable_pns else []), '-f', 'adts', source])
        frames = adts_frames(source.read_bytes(), args.channels)
        targets, prerolls, compared = args.targets, args.prerolls, 5
        if any(target < 0 for target in targets) or any(pre < 0 for pre in prerolls) or \
                any(pre > target for pre in prerolls for target in targets):
            raise ValueError('each preroll must be nonnegative and no greater than every target')
        end = max(targets) + 10
        if len(frames) < end:
            raise ValueError('insufficient AAC packets')
        names = ['full']
        (out / 'full.aac').write_bytes(b''.join(frames[:end]))
        for target in targets:
            for pre in prerolls:
                name = f't{target}-pre{pre}'
                names.append(name)
                (out / (name + '.aac')).write_bytes(b''.join(frames[target - pre:target + 10]))
        repeat = f't{targets[0]}-pre{prerolls[0]}'
        names.append(repeat + '-repeat')
        (out / (repeat + '-repeat.aac')).write_bytes((out / (repeat + '.aac')).read_bytes())
        java = ROOT / 'android/src/test/device/SessionAacPrerollProbe.java'
        android = args.sdk / 'platforms/android-35/android.jar'
        classes = out / 'classes'
        classes.mkdir()
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', android, '-d', classes, java])
        jar = out / 'probe.jar'
        run([args.sdk / 'build-tools/35.0.0/d8.bat', '--lib', android, '--output', jar,
             *sorted(classes.rglob('*.class'))])
        adb = ['adb', '-s', args.device]
        remote = '/data/local/tmp/playback-aac-preroll-' + out.name
        with keep_awake(adb) as wake_errors:
            run(adb + ['shell', 'mkdir', '-p', remote])
            for path in [jar, *(out / (name + '.aac') for name in names)]:
                run(adb + ['push', path, remote + '/' + path.name])
                if run(adb + ['shell', 'sha256sum', remote + '/' + path.name]).split()[0] != sha(path):
                    raise RuntimeError('device artifact mismatch: ' + path.name)
            output = run(adb + ['shell', 'env', 'CLASSPATH=' + remote + '/probe.jar', 'timeout', '90',
                                'app_process', '/system/bin', 'com.ai.playback.internal.SessionAacPrerollProbe',
                                remote, str(args.channels), *names], 100)
            (out / 'device.log').write_text(output, encoding='utf-8')
            if 'PASS isolated AAC decoder experiment' not in output:
                raise RuntimeError('device experiment did not complete')
            for name in names:
                run(adb + ['pull', remote + '/' + name + '.pcm', out / (name + '.pcm')])
            if wake_errors:
                raise RuntimeError('screen keep-awake failed: ' + str(wake_errors))
        full = (out / 'full.pcm').read_bytes()
        metrics = {str(target): {str(pre): compare(full, (out / f't{target}-pre{pre}.pcm').read_bytes(),
                                                    target, pre, compared, args.channels) for pre in prerolls}
                   for target in targets}
        result.update(result='OBSERVED', source_sha256=sha(source), java_sha256=sha(java), target_frames=targets,
                      frame_count=len(frames), metrics=metrics,
                      identical_input_repeat_pcm_equal=(out / (repeat + '.pcm')).read_bytes() ==
                          (out / (repeat + '-repeat.pcm')).read_bytes(), device_output=output.strip())
    except BaseException as error:
        result.update(result='FAIL', failure=repr(error))
        raise
    finally:
        (out / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
